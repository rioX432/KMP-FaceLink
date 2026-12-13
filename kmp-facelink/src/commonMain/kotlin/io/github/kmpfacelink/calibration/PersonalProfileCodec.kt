@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibration.CalibrationRange
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.sha256Hex

/**
 * One validated personal profile: its revision, what it is bound to, the frozen per-channel ranges and its wall-clock
 * validity window. Identity is [contentSha256], the SHA-256 of the canonical encoding, so two records are equal
 * exactly when every field is.
 */
internal class PersonalProfileRecord(
    val revision: ULong,
    val binding: PersonalProfileBinding,
    ranges: Map<BlendShape, CalibrationRange>,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
) {
    /** Ranges in canonical (declaration) order. */
    val ranges: Map<BlendShape, CalibrationRange> =
        ranges.entries.sortedBy { it.key.ordinal }.associateTo(LinkedHashMap()) { it.key to it.value }

    init {
        require(ranges.isNotEmpty()) { "a profile must hold at least one channel" }
        require(issuedAtEpochMs >= 0L && expiresAtEpochMs > issuedAtEpochMs) { "expiry must follow issue time" }
    }

    val contentSha256: String by lazy { sha256Hex(PersonalProfileCodec.body(this).encodeToByteArray()) }

    override fun equals(other: Any?): Boolean =
        other is PersonalProfileRecord && other.contentSha256 == contentSha256

    override fun hashCode(): Int = contentSha256.hashCode()

    // Never prints ranges, which are derived from the person's face.
    override fun toString(): String = "PersonalProfileRecord(revision=$revision, sha256=$contentSha256)"
}

/** Result of decoding persisted profile text. Nothing is decoded partially. */
internal sealed interface PersonalProfileDecodeResult {
    class Decoded(val record: PersonalProfileRecord) : PersonalProfileDecodeResult

    class UnsupportedVersion(val version: String) : PersonalProfileDecodeResult

    class Corrupt(val reason: String) : PersonalProfileDecodeResult
}

/**
 * Versioned, hash-checked text codec for [PersonalProfileRecord]. It only converts between a record and a string; it
 * performs no file, network or logging I/O, and storing the text locally is the host's choice.
 *
 * Format version 1 is one `key=value` line per field in a fixed order, each line ending in `\n`. Free-text values
 * are hex-encoded UTF-8, floats are the hex of their IEEE-754 bits (so a round trip is bit-exact), and the final
 * line is `sha256=` followed by the SHA-256 of every preceding byte. Any deviation (unknown key, wrong order,
 * truncation, extra byte, bad hash, non-canonical spelling) decodes as [PersonalProfileDecodeResult.Corrupt].
 */
internal object PersonalProfileCodec {
    const val FORMAT_VERSION: String = "1"
    const val MAX_ENCODED_LENGTH: Int = 16_384

    private const val MAGIC = "kmpfl-personal-profile"
    private const val NONE = "-"
    private const val VERSION_PREFIX = "version="
    private const val HASH_KEY = "sha256"
    private const val SHA256_HEX_LENGTH = 64
    private const val CHANNEL_FIELDS = 3
    private const val POWER_PREFIX = "power-e"

    fun encode(record: PersonalProfileRecord): String {
        val body = body(record)
        return body + ProfileText.line(HASH_KEY, sha256Hex(body.encodeToByteArray()))
    }

    fun decode(text: String): PersonalProfileDecodeResult {
        if (text.length > MAX_ENCODED_LENGTH) return corrupt("too long")
        val lines = text.removeSuffix("\n").split('\n')
        val version = lines.getOrNull(1)?.takeIf { it.startsWith(VERSION_PREFIX) }?.removePrefix(VERSION_PREFIX)
        val envelopeError = when {
            !text.endsWith("\n") -> "truncated"
            lines.first() != MAGIC -> "not a personal profile"
            else -> null
        }
        if (envelopeError != null || version == null) return corrupt(envelopeError ?: "missing version")
        if (version != FORMAT_VERSION) return PersonalProfileDecodeResult.UnsupportedVersion(version)
        val hashError = hashError(text, lines.last())
        if (hashError != null) return corrupt(hashError)
        return try {
            val record = parse(lines.subList(2, lines.size - 1))
            // Exactly one text per record: leading zeros, signs or other spellings of the same value are rejected.
            require(encode(record) == text) { "non-canonical encoding" }
            PersonalProfileDecodeResult.Decoded(record)
        } catch (error: IllegalArgumentException) {
            corrupt(error.message ?: "invalid field")
        }
    }

    private fun hashError(text: String, hashLine: String): String? {
        val expected = hashLine.removePrefix("$HASH_KEY=")
        val body = text.dropLast(hashLine.length + 1)
        return when {
            expected == hashLine || expected.length != SHA256_HEX_LENGTH -> "missing hash"
            sha256Hex(body.encodeToByteArray()) != expected -> "hash mismatch"
            else -> null
        }
    }

    /** Canonical bytes covered by the hash: everything except the final hash line. */
    fun body(record: PersonalProfileRecord): String = buildString {
        val binding = record.binding
        append(MAGIC).append('\n')
        append(ProfileText.line(VERSION_PREFIX.dropLast(1), FORMAT_VERSION))
        append(ProfileText.line("revision", record.revision.toString()))
        append(ProfileText.line("enrollment", ProfileText.hex(binding.enrollment.opaqueValue)))
        append(ProfileText.line("source", binding.source.name))
        append(ProfileText.line("enrollmentKind", binding.arm.enrollment.name))
        append(ProfileText.line("mapping", binding.arm.mapping.wireName()))
        append(ProfileText.line("preprocessing", ProfileText.hex(binding.preprocessingId)))
        append(ProfileText.line("estimator", binding.estimatorFamily.name))
        append(ProfileText.line("model", binding.modelSha256?.let(ProfileText::hex) ?: NONE))
        val input = binding.inputWidth?.let { width -> "${width}x${binding.inputHeight}" } ?: NONE
        append(ProfileText.line("input", input))
        append(ProfileText.line("mirrored", binding.mirroredBeforeInference.toString()))
        append(ProfileText.line("configuration", binding.configurationFingerprint))
        append(ProfileText.line("issuedAt", record.issuedAtEpochMs.toString()))
        append(ProfileText.line("expiresAt", record.expiresAtEpochMs.toString()))
        for ((shape, range) in record.ranges) {
            val neutral = ProfileText.floatHex(range.neutral)
            val channel = "${shape.arKitName}:$neutral:${ProfileText.floatHex(range.span)}"
            append(ProfileText.line("channel", channel))
        }
    }

    private fun parse(fields: List<String>): PersonalProfileRecord {
        val reader = FieldReader(fields)
        val revision = requireNotNull(reader.next("revision").toULongOrNull()) { "bad revision" }
        val enrollment = ParticipantEnrollmentBinding(ProfileText.unhex(reader.next("enrollment")))
        val source = enumValue<PersonalFaceCalibrationSource>(reader.next("source"))
        val enrollmentKind = enumValue<PersonalFaceCalibrationArm.Enrollment>(reader.next("enrollmentKind"))
        val arm = PersonalFaceCalibrationArm(enrollmentKind, mapping(reader.next("mapping")))
        val preprocessing = ProfileText.unhex(reader.next("preprocessing"))
        require(preprocessing.isNotBlank()) { "bad preprocessing" }
        val family = enumValue<FaceTrackingBackend>(reader.next("estimator"))
        val model = reader.next("model").let { if (it == NONE) null else ProfileText.unhex(it) }
        val (width, height) = size(reader.next("input"))
        val mirrored = requireNotNull(reader.next("mirrored").toBooleanStrictOrNull()) { "bad mirrored" }
        val configuration = reader.next("configuration")
        require(configuration.length == SHA256_HEX_LENGTH && configuration.all(ProfileText::isLowerHex)) {
            "bad configuration"
        }
        val issuedAt = requireNotNull(reader.next("issuedAt").toLongOrNull()) { "bad issuedAt" }
        val expiresAt = requireNotNull(reader.next("expiresAt").toLongOrNull()) { "bad expiresAt" }
        val ranges = LinkedHashMap<BlendShape, CalibrationRange>()
        while (reader.hasNext()) {
            val (shape, range) = channel(reader.next("channel"))
            require(ranges.put(shape, range) == null) { "duplicate channel" }
        }
        val binding = PersonalProfileBinding(
            enrollment, source, arm, preprocessing, family, model, width, height, mirrored, configuration,
        )
        return PersonalProfileRecord(revision, binding, ranges, issuedAt, expiresAt)
    }

    private class FieldReader(private val fields: List<String>) {
        private var index = 0

        fun hasNext(): Boolean = index < fields.size

        fun next(key: String): String {
            val field = requireNotNull(fields.getOrNull(index)) { "missing $key" }
            index++
            val value = field.removePrefix("$key=")
            require(value != field) { "expected $key" }
            return value
        }
    }

    private fun channel(value: String): Pair<BlendShape, CalibrationRange> {
        val parts = value.split(':')
        require(parts.size == CHANNEL_FIELDS) { "bad channel" }
        val shape = requireNotNull(BlendShape.fromArKitName(parts[0])) { "unknown channel" }
        val neutral = ProfileText.parseFloatHex(parts[1])
        return shape to CalibrationRange(neutral = neutral, span = ProfileText.parseFloatHex(parts[2]))
    }

    private fun size(value: String): Pair<Int?, Int?> {
        if (value == NONE) return null to null
        val parts = value.split('x')
        require(parts.size == 2) { "bad input" }
        val width = requireNotNull(parts[0].toIntOrNull()?.takeIf { it > 0 }) { "bad input" }
        val height = requireNotNull(parts[1].toIntOrNull()?.takeIf { it > 0 }) { "bad input" }
        return width to height
    }

    private fun mapping(value: String): PersonalFaceCalibrationArm.Mapping {
        if (value == PersonalFaceCalibrationArm.Mapping.Linear.revisionName) {
            return PersonalFaceCalibrationArm.Mapping.Linear
        }
        val permille = requireNotNull(value.removePrefix(POWER_PREFIX).toIntOrNull()) { "bad mapping" }
        require(value.startsWith(POWER_PREFIX)) { "bad mapping" }
        return PersonalFaceCalibrationArm.Mapping.PowerCurve(permille)
    }

    private fun PersonalFaceCalibrationArm.Mapping.wireName(): String = when (this) {
        PersonalFaceCalibrationArm.Mapping.Linear -> revisionName
        is PersonalFaceCalibrationArm.Mapping.PowerCurve -> "$POWER_PREFIX$exponentPermille"
    }

    private inline fun <reified T : Enum<T>> enumValue(name: String): T =
        requireNotNull(enumValues<T>().firstOrNull { it.name == name }) { "unknown ${T::class.simpleName}" }
}

private fun corrupt(reason: String): PersonalProfileDecodeResult = PersonalProfileDecodeResult.Corrupt(reason)

/** Text helpers for [PersonalProfileCodec]: lines, bit-exact float hex and hex-encoded UTF-8. */
private object ProfileText {
    private const val HEX_RADIX = 16
    private const val BYTE_MASK = 0xff
    private const val FLOAT_HEX_LENGTH = 8
    private const val BYTE_HEX_LENGTH = 2

    fun line(key: String, value: String): String = "$key=$value\n"

    fun floatHex(value: Float): String =
        value.toRawBits().toUInt().toString(HEX_RADIX).padStart(FLOAT_HEX_LENGTH, '0')

    fun parseFloatHex(value: String): Float {
        require(value.length == FLOAT_HEX_LENGTH && value.all(::isLowerHex)) { "bad float" }
        return Float.fromBits(value.toUInt(HEX_RADIX).toInt())
    }

    fun hex(value: String): String = value.encodeToByteArray().joinToString("") { byte ->
        (byte.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(BYTE_HEX_LENGTH, '0')
    }

    fun unhex(value: String): String {
        require(value.isNotEmpty() && value.length % BYTE_HEX_LENGTH == 0 && value.all(::isLowerHex)) { "bad hex" }
        val bytes = ByteArray(value.length / BYTE_HEX_LENGTH) { index ->
            value.substring(index * BYTE_HEX_LENGTH, (index + 1) * BYTE_HEX_LENGTH).toInt(HEX_RADIX).toByte()
        }
        val decoded = bytes.decodeToString()
        require(decoded.encodeToByteArray().contentEquals(bytes)) { "bad utf-8" }
        return decoded
    }

    fun isLowerHex(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f'
}
