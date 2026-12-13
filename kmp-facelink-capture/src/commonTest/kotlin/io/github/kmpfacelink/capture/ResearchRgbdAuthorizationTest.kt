package io.github.kmpfacelink.capture

import io.github.kmpfacelink.capture.ResearchRgbdFixtures.TAKE_ID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ResearchRgbdAuthorizationTest {
    private fun authorization(key: String, value: String) = ResearchRgbdFixtures.authorizationBytes(mapOf(key to value))

    @Test
    fun `granted synthetic authorization binds its own digest`() {
        val bytes = ResearchRgbdFixtures.authorizationBytes()
        val decision = ResearchRgbdFixtures.gate().verify(bytes, ResearchRgbdFixtures.expectation())
        val granted = assertIs<ResearchAuthorizationDecision.Granted>(decision)
        assertEquals(testContentDigest.digest(bytes), granted.sha256)
        assertEquals(ResearchRgbdFixtures.RUN_ID, granted.authorization.runId)
    }

    @Test
    fun `every malformed, mismatched or unsigned file is denied`() {
        val gate = ResearchRgbdFixtures.gate()
        val expectation = ResearchRgbdFixtures.expectation()
        val good = ResearchRgbdFixtures.authorizationBytes().decodeToString()
        val denied = listOf(
            "crlf" to good.replace("\n", "\r\n").encodeToByteArray(),
            "no terminal LF" to good.dropLast(1).encodeToByteArray(),
            "unsigned" to ResearchRgbdFixtures.authorizationBytes(sign = false),
            "edited after signing" to good.replace("NAMED_LOCAL_RESEARCHERS", "EVERYONE").encodeToByteArray(),
            "wider purpose" to ResearchRgbdFixtures.authorizationBytes(mapOf("purpose" to "MODEL_TRAINING")),
            "transfer allowed" to ResearchRgbdFixtures.authorizationBytes(mapOf("transfer" to "UPLOAD")),
            "other storage" to authorization("storageProfile", "COEFFICIENTS_ONLY_V1"),
            "expired" to ResearchRgbdFixtures.authorizationBytes(mapOf("retentionExpiresAt" to "2026-12-12T00:00:00Z")),
            "non-canonical time" to authorization("retentionExpiresAt", "2027-01-01"),
            "zero cap" to ResearchRgbdFixtures.authorizationBytes(mapOf("maxTakeBytes" to "0")),
            "uppercase digest" to authorization("rightsReceiptSha256", "A".repeat(64)),
            "unknown key" to good.replace("signingKeyId=", "signingKey=").encodeToByteArray(),
            "unreviewed key" to ResearchRgbdFixtures.authorizationBytes(mapOf("signingKeyId" to "b".repeat(64))),
        )
        for ((label, bytes) in denied) {
            assertIs<ResearchAuthorizationDecision.Denied>(gate.verify(bytes, expectation), label)
        }
        assertIs<ResearchAuthorizationDecision.Denied>(
            gate.verify(good.encodeToByteArray(), ResearchRgbdFixtures.expectation(runId = "other"))
        )
        assertIs<ResearchAuthorizationDecision.Denied>(
            gate.verify(good.encodeToByteArray(), ResearchRgbdFixtures.expectation(permitSynthetic = false)),
        )
    }

    @Test
    fun `verifier that throws denies instead of granting`() {
        val gate = ResearchAuthorizationGate({ _, _, _ -> error("verifier unavailable") }, testContentDigest)
        val decision = gate.verify(ResearchRgbdFixtures.authorizationBytes(), ResearchRgbdFixtures.expectation())
        assertIs<ResearchAuthorizationDecision.Denied>(decision)
    }

    @Test
    fun `denied authorization opens neither the manifest nor any payload`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        val callsAfterPublish = store.calls
        val reader = ResearchRgbdFixtures.reader(store)
        val requests = listOf(
            ResearchRgbdFixtures.authorizationBytes(sign = false) to ResearchRgbdFixtures.expectation(),
            ResearchRgbdFixtures.authorizationBytes() to ResearchRgbdFixtures.expectation(now = "2027-02-01T00:00:00Z"),
            ResearchRgbdFixtures.authorizationBytes() to ResearchRgbdFixtures.expectation(permitSynthetic = false),
            ResearchRgbdFixtures.authorizationBytes() to ResearchRgbdFixtures.expectation(runId = "other"),
        )
        for ((bytes, expectation) in requests) {
            assertIs<ResearchOpenResult.Denied>(reader.open(TAKE_ID, bytes, expectation))
        }
        assertEquals(callsAfterPublish, store.calls)
        assertTrue(store.reads.isEmpty())
    }

    @Test
    fun `granted open reads the manifest before any payload file`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        ResearchRgbdFixtures.openTake(store)
        assertEquals(ResearchRgbdFormat.MANIFEST_FILE, store.reads.first())
        assertEquals(ResearchRgbdFormat.PAYLOAD_FILES.toSet(), store.reads.drop(1).toSet())
    }
}
