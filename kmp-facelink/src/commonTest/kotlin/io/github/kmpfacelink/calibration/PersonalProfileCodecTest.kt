@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibration.CalibrationRange
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.MutableClock
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.START_EPOCH_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.TTL_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.committed
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.context
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.enroll
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.epoch
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.jaw
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.left
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.lifecycle
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.sha256Hex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersonalProfileCodecTest {
    @Test
    fun roundTripIsBitExactForEveryArmAndForCoefficientOnlyInput() {
        // Arrange
        val power = PersonalFaceCalibrationArm(
            PersonalFaceCalibrationArm.Enrollment.NEUTRAL_AND_ACTIVATION,
            PersonalFaceCalibrationArm.Mapping.PowerCurve(POWER_PERMILLE),
        )
        val coefficientOnly = context(
            epoch(
                model = DimensionValue.NotApplicable,
                width = DimensionValue.NotApplicable,
                height = DimensionValue.NotApplicable,
            ),
        )
        val records = listOf(
            committed(enroll(lifecycle())).record,
            committed(enroll(lifecycle(), arm = power)).record,
            committed(enroll(lifecycle(), context = coefficientOnly)).record,
        )

        for (record in records) {
            // Act
            val text = PersonalProfileCodec.encode(record)
            val decoded = assertIs<PersonalProfileDecodeResult.Decoded>(PersonalProfileCodec.decode(text)).record

            // Assert
            assertEquals(record, decoded)
            assertEquals(record.binding, decoded.binding)
            assertEquals(record.ranges.mapValues { it.value.bits() }, decoded.ranges.mapValues { it.value.bits() })
            assertEquals(text, PersonalProfileCodec.encode(decoded))
        }
        assertNull(records[2].binding.modelSha256)
        assertEquals("none", records[2].binding.inputOrientation)
    }

    @Test
    fun everySingleCharacterCorruptionAndEveryTruncationIsRejected() {
        // Arrange
        val text = assertNotNull(lifecycle().also { committed(enroll(it)) }.exportProfile())

        // Act / Assert
        for (index in text.indices) {
            val replacement = if (text[index] == '0') '1' else '0'
            val corrupted = text.substring(0, index) + replacement + text.substring(index + 1)
            assertFalse(PersonalProfileCodec.decode(corrupted) is PersonalProfileDecodeResult.Decoded, "at $index")
        }
        for (length in 0 until text.length) {
            val truncated = text.substring(0, length)
            assertFalse(PersonalProfileCodec.decode(truncated) is PersonalProfileDecodeResult.Decoded, "length $length")
        }
        assertFalse(PersonalProfileCodec.decode(text + "\n") is PersonalProfileDecodeResult.Decoded)
        assertFalse(PersonalProfileCodec.decode(text + "x") is PersonalProfileDecodeResult.Decoded)
    }

    @Test
    fun corruptedProfileImportIsRefusedAndLeavesTheLifecycleUnchanged() {
        // Arrange
        val source = lifecycle()
        committed(enroll(source))
        val text = assertNotNull(source.exportProfile())
        val target = lifecycle()
        committed(enroll(target, neutral = mapOf(left to 0.12f, PersonalProfileFixtures.right to 0.2f, jaw to 0.05f)))
        val before = target.snapshot()
        val flipped = text.replaceFirst("channel=eyeBlinkLeft:", "channel=eyeBlinkLeft:".uppercase())

        // Act
        val results = listOf(flipped, text.dropLast(2), "", text.replace("\n", "\r\n")).map(target::importProfile)

        // Assert
        assertTrue(results.all { it == PersonalProfileRefusal.CORRUPT_PROFILE }, "$results")
        assertEquals(before, target.snapshot())
    }

    @Test
    fun aValidlyHashedButUnsupportedVersionOrNonCanonicalTextIsRefused() {
        // Arrange
        val text = assertNotNull(lifecycle().also { committed(enroll(it)) }.exportProfile())
        val future = rehash(text.replaceFirst("version=1\n", "version=2\n"))
        val leadingZero = rehash(text.replaceFirst("revision=1\n", "revision=01\n"))
        val unknownKey = rehash(text.replaceFirst("mirrored=false\n", "mirrored=false\nextra=1\n"))

        // Act / Assert
        assertIs<PersonalProfileDecodeResult.UnsupportedVersion>(PersonalProfileCodec.decode(future))
        assertIs<PersonalProfileDecodeResult.Corrupt>(PersonalProfileCodec.decode(leadingZero))
        assertIs<PersonalProfileDecodeResult.Corrupt>(PersonalProfileCodec.decode(unknownKey))
        val target = lifecycle()
        assertEquals(PersonalProfileRefusal.UNSUPPORTED_VERSION, target.importProfile(future))
        assertEquals(PersonalProfileRefusal.CORRUPT_PROFILE, target.importProfile(leadingZero))
        // The rehashed original itself is still valid, so the helper does not mask a failure.
        assertIs<PersonalProfileDecodeResult.Decoded>(PersonalProfileCodec.decode(rehash(text)))
    }

    @Test
    fun wellFormedTextWithRangesTheFitCouldNotProduceIsRefusedOnImport() {
        // Arrange
        val valid = committed(enroll(lifecycle())).record
        val badRanges = listOf(
            CalibrationRange(neutral = 0.1f, span = 0f),
            CalibrationRange(neutral = Float.NaN, span = 0.5f),
            CalibrationRange(neutral = 1.5f, span = 0.5f),
        )

        for (range in badRanges) {
            val record = PersonalProfileRecord(
                valid.revision,
                valid.binding,
                mapOf(left to range),
                START_EPOCH_MS,
                START_EPOCH_MS + TTL_MS,
            )
            val text = PersonalProfileCodec.encode(record)

            // Act
            val result = PersonalProfileLifecycle(MutableClock(), TTL_MS).also { it.optIn() }.importProfile(text)

            // Assert
            assertIs<PersonalProfileDecodeResult.Decoded>(PersonalProfileCodec.decode(text))
            assertEquals(PersonalProfileRefusal.INVALID_PROFILE, result, "range $range")
        }
    }

    @Test
    fun printedRecordsAndBindingsExposeNoRangesOrEnrollment() {
        // Arrange
        val record = committed(enroll(lifecycle())).record

        // Act
        val printed = listOf(record.toString(), record.binding.toString(), lifecycle().snapshot().toString())

        // Assert
        for (text in printed) {
            assertFalse(PersonalProfileFixtures.ENROLLMENT in text, text)
            assertFalse("neutral" in text, text)
            assertFalse("span" in text, text)
        }
        assertTrue(record.contentSha256 in record.toString())
    }

    private fun CalibrationRange.bits(): Pair<Int, Int> = neutral.toRawBits() to span.toRawBits()

    /** Replaces the hash line so a deliberate field edit is tested beyond the hash check. */
    private fun rehash(text: String): String {
        val body = text.substringBeforeLast("sha256=")
        return body + "sha256=" + sha256Hex(body.encodeToByteArray()) + "\n"
    }

    private companion object {
        const val POWER_PERMILLE = 500
    }
}
