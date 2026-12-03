package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.util.createSmoother
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FaceAnchorReacquisitionTest {

    @Test
    fun onlyTheActiveAnchorCanDiscardSmoothingHistory() {
        val smoother = checkNotNull(FaceTrackerConfig().createSmoother())
        val continuity = FaceAnchorContinuity<String>(smoother::reset)

        continuity.onUpdate("active")
        smoother.smooth(mapOf(SHAPE to 1f), 100L)
        assertFalse(continuity.onRemoval("other"))
        continuity.onUpdate("active")
        assertEquals(0.5f, smoother.smooth(mapOf(SHAPE to 0f), 133L).getValue(SHAPE))

        assertTrue(continuity.onRemoval("active"))
        assertFalse(continuity.onRemoval("active"))
        continuity.onUpdate("replacement")
        assertEquals(0f, smoother.smooth(mapOf(SHAPE to 0f), 166L).getValue(SHAPE))
    }

    @Test
    fun replacementDiscardsHistoryEvenWhenRemovalArrivesLater() {
        val smoother = checkNotNull(FaceTrackerConfig().createSmoother())
        val continuity = FaceAnchorContinuity<String>(smoother::reset)

        continuity.onUpdate("previous")
        smoother.smooth(mapOf(SHAPE to 1f), 100L)
        continuity.onUpdate("replacement")
        assertEquals(0f, smoother.smooth(mapOf(SHAPE to 0f), 133L).getValue(SHAPE))

        assertFalse(continuity.onRemoval("previous"))
        assertEquals(0.5f, smoother.smooth(mapOf(SHAPE to 1f), 166L).getValue(SHAPE))
    }

    private companion object {
        private val SHAPE = BlendShape.MOUTH_SMILE_LEFT
    }
}
