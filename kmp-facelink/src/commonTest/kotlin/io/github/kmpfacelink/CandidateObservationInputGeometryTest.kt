@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateImageGeometry
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CandidateObservationInputGeometryTest {
    private val identity = CandidateInputIdentity(3u, 7u, 0, 21)

    @Test
    fun oldConstructorsKeepKnownImageGeometryAndFeaturePlanes() {
        val landmark = FaceLandmark(0.4f, 0.6f)
        val values = mapOf(BlendShape.EYE_BLINK_LEFT to 0f)
        val features = mapOf("sample" to listOf(0.5f))
        val plain = CandidateObservationInput(identity, values, listOf(landmark), 640, 480)
        val withFeatures = CandidateObservationInput(identity, values, listOf(landmark), 640, 480, features)
        for (input in listOf(plain, withFeatures)) {
            assertSame(identity, input.identity)
            assertEquals(DimensionValue.Known(CandidateImageGeometry(640, 480)), input.imageGeometry)
            assertEquals(640, input.sourceImageWidth)
            assertEquals(480, input.sourceImageHeight)
            assertEquals(values, input.estimator)
            assertEquals(listOf(landmark), input.landmarks)
        }
        assertTrue(plain.featurePlanes.isEmpty())
        assertEquals(features, withFeatures.featurePlanes)
        for ((width, height) in listOf(0 to 480, -1 to 480, 640 to 0, 640 to -1)) {
            assertFailsWith<IllegalArgumentException> {
                CandidateObservationInput(identity, values, emptyList(), width, height)
            }
            assertFailsWith<IllegalArgumentException> {
                CandidateObservationInput(identity, values, emptyList(), width, height, features)
            }
            assertFailsWith<IllegalArgumentException> { CandidateImageGeometry(width, height) }
        }
    }

    @Test
    fun coefficientOnlyInputHasNoImageAndKeepsAnEstimatorSnapshot() {
        val values = mutableMapOf(BlendShape.EYE_BLINK_LEFT to 0f)
        val input = CandidateObservationInput(identity, values)
        values.clear()

        assertSame(identity, input.identity)
        assertEquals(3uL, input.identity.contextEpochId)
        assertEquals(7uL, input.identity.processingStateRevision)
        assertEquals(0, input.identity.faceIndex)
        assertEquals(21L, input.identity.timestampMs)
        assertEquals(DimensionValue.NotApplicable, input.imageGeometry)
        assertEquals(0, input.sourceImageWidth)
        assertEquals(0, input.sourceImageHeight)
        assertTrue(input.landmarks.isEmpty())
        assertTrue(input.featurePlanes.isEmpty())
        assertEquals(mapOf(BlendShape.EYE_BLINK_LEFT to 0f), input.estimator)
    }
}
