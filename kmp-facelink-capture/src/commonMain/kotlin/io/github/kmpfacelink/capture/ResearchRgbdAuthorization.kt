package io.github.kmpfacelink.capture

/**
 * Canonical, signed permission for one opt-in RGB-D research run.
 *
 * The file follows the same canonical-LF, fixed-order rule as the Session-C execution authorization
 * in `captureApp/REVIEW-AUTHORIZATION.md`. It states rights, allowed purpose, on-device storage,
 * retention, access and transfer before anything is recorded or reopened. Purpose, storage and
 * transfer have exactly one accepted value each, so a file cannot widen them.
 *
 * Common code never carries a signing key or an accepting default: the platform supplies the
 * reviewed public-key verifier, and without one every request is denied.
 */
internal data class ResearchRgbdAuthorization(
    val runId: String,
    val rightsReceiptSha256: String,
    val faceDataPolicyReviewSha256: String,
    val accessScope: String,
    val retentionExpiresAtUtc: String,
    val maxTakeBytes: Long,
    val fixture: String,
    val signingKeyId: String,
)

/** Platform P-256 (or equivalent reviewed) verifier over the signed canonical prefix. */
internal fun interface ResearchAuthorizationSignatureVerifier {
    fun verify(signedBytes: ByteArray, signatureDerHex: String, signingKeyId: String): Boolean
}

/** What the caller expects; every field is required and none has an accepting default. */
internal data class ResearchAuthorizationExpectation(
    val runId: String,
    val signingKeyId: String,
    val nowUtc: String,
    val permitSyntheticFixture: Boolean = false,
)

internal sealed interface ResearchAuthorizationDecision {
    data class Granted(val authorization: ResearchRgbdAuthorization, val sha256: String) : ResearchAuthorizationDecision

    data class Denied(val reason: String) : ResearchAuthorizationDecision
}

/** Validates bytes, binding and signature. It reads no take payload and has no side effects. */
internal class ResearchAuthorizationGate(
    private val signatureVerifier: ResearchAuthorizationSignatureVerifier,
    private val digest: H2Sha256,
) {
    fun verify(bytes: ByteArray, expected: ResearchAuthorizationExpectation): ResearchAuthorizationDecision {
        val values = try {
            parseCanonical(bytes)
        } catch (failure: IllegalArgumentException) {
            return ResearchAuthorizationDecision.Denied(failure.message ?: "malformed authorization")
        }
        val reason = bindingFailure(values, expected) ?: signatureFailure(bytes, values)
        if (reason != null) return ResearchAuthorizationDecision.Denied(reason)
        return ResearchAuthorizationDecision.Granted(toAuthorization(values), digest.digest(bytes))
    }

    private fun bindingFailure(values: Map<String, String>, expected: ResearchAuthorizationExpectation): String? {
        val fixed = FIXED_VALUES.entries.firstOrNull { (key, value) -> values.getValue(key) != value }
        val digests = listOf("rightsReceiptSha256", "faceDataPolicyReviewSha256", "signingKeyId")
        val maxBytes = values.getValue("maxTakeBytes").toLongOrNull()
        return when {
            fixed != null -> "authorization ${fixed.key} is not ${fixed.value}"
            digests.any { !values.getValue(it).isLowercaseSha256() } -> "authorization digest is malformed"
            values.getValue("runId") != expected.runId || expected.runId.isBlank() -> "authorization run mismatch"
            values.getValue("accessScope").isBlank() -> "authorization access scope is missing"
            !values.getValue("retentionExpiresAt").matches(UTC_INSTANT) || !expected.nowUtc.matches(UTC_INSTANT) ->
                "authorization time is not canonical UTC"
            values.getValue("retentionExpiresAt") <= expected.nowUtc -> "authorization retention has expired"
            maxBytes == null || maxBytes <= 0 -> "authorization storage cap is invalid"
            !fixtureAccepted(
                values.getValue("fixture"),
                expected.permitSyntheticFixture
            ) -> "authorization fixture refused"
            values.getValue("signingKeyId") != expected.signingKeyId -> "authorization key is not the reviewed key"
            else -> null
        }
    }

    private fun signatureFailure(bytes: ByteArray, values: Map<String, String>): String? {
        val signature = values.getValue("signatureDerHex")
        if (!signature.matches(LOWER_HEX) || signature.length % 2 != 0) return "authorization signature is malformed"
        val signedPrefix = bytes.decodeToString().substringBeforeLast("signatureDerHex=").encodeToByteArray()
        val verified = try {
            signatureVerifier.verify(signedPrefix, signature, values.getValue("signingKeyId"))
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
        return if (verified) null else "authorization signature rejected"
    }

    private fun toAuthorization(values: Map<String, String>): ResearchRgbdAuthorization = ResearchRgbdAuthorization(
        runId = values.getValue("runId"),
        rightsReceiptSha256 = values.getValue("rightsReceiptSha256"),
        faceDataPolicyReviewSha256 = values.getValue("faceDataPolicyReviewSha256"),
        accessScope = values.getValue("accessScope"),
        retentionExpiresAtUtc = values.getValue("retentionExpiresAt"),
        maxTakeBytes = values.getValue("maxTakeBytes").toLong(),
        fixture = values.getValue("fixture"),
        signingKeyId = values.getValue("signingKeyId"),
    )

    companion object {
        const val SCHEMA: String = "facelink-rgbd-research-authorization-v1"
        const val PURPOSE: String = "RGBD_RESEARCH_REPLAY_ONLY"
        const val STORAGE_SCOPE: String = "APP_CONTAINER_LOCAL_ONLY"
        const val TRANSFER: String = "NONE"
        const val PRODUCTION_FIXTURE: String = "PRODUCTION"
        const val SYNTHETIC_FIXTURE: String = "SYNTHETIC_TEST_ONLY"

        /** Signed canonical line order. The last line carries the signature over all preceding lines. */
        val KEYS: List<String> = listOf(
            "schema", "protocolId", "storageProfile", "runId", "purpose", "rightsReceiptSha256",
            "faceDataPolicyReviewSha256", "storageScope", "accessScope", "retentionExpiresAt", "transfer",
            "maxTakeBytes", "fixture", "signingKeyId", "signatureDerHex",
        )

        private val FIXED_VALUES: Map<String, String> = mapOf(
            "schema" to SCHEMA,
            "protocolId" to RESEARCH_RGBD_17_PROTOCOL_ID,
            "storageProfile" to CaptureStorageProfile.RESEARCH_RGBD_V1.name,
            "purpose" to PURPOSE,
            "storageScope" to STORAGE_SCOPE,
            "transfer" to TRANSFER,
        )
        private val UTC_INSTANT = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z""")
        private val LOWER_HEX = Regex("[0-9a-f]+")

        private fun fixtureAccepted(fixture: String, permitSynthetic: Boolean): Boolean =
            fixture == PRODUCTION_FIXTURE || permitSynthetic && fixture == SYNTHETIC_FIXTURE

        /** Exact LF UTF-8, one `key=value` per line in [KEYS] order, no whitespace or duplicates. */
        fun parseCanonical(bytes: ByteArray): Map<String, String> {
            val text = bytes.decodeToString()
            require(text.encodeToByteArray().contentEquals(bytes) && '\r' !in text && text.endsWith('\n')) {
                "authorization must be canonical LF UTF-8"
            }
            val lines = text.split('\n')
            require(lines.size == KEYS.size + 1 && lines.last().isEmpty()) {
                "authorization must have exactly ${KEYS.size} lines"
            }
            return lines.dropLast(1).mapIndexed { index, line ->
                val separator = line.indexOf('=')
                require(
                    separator > 0 && separator == line.lastIndexOf('=')
                ) { "invalid authorization line ${index + 1}" }
                val key = line.substring(0, separator)
                val value = line.substring(separator + 1)
                require(key == KEYS[index]) { "authorization order mismatch" }
                require(value.isNotEmpty() && value.trim() == value && value.none { it.isWhitespace() }) {
                    "authorization value for $key is not canonical"
                }
                key to value
            }.toMap()
        }
    }
}
