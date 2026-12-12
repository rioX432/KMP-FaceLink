package io.github.kmpfacelink.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Clock-domain and unit-conversion contract for tracking timestamps (#986). */
class TrackingClockTest {

    private val elapsed = TrackingClockDomain(TrackingClockKind.ANDROID_ELAPSED_REALTIME)
    private val wall = TrackingClockDomain(TrackingClockKind.UNIX_WALL_CLOCK)

    @Test
    fun millisMicrosAndSecondsConvertToTheSameNanosecondInstant() {
        val fromMillis = ClockInstant.fromMillis(elapsed, 1_500)
        val fromMicros = ClockInstant.fromMicros(elapsed, 1_500_000)
        val fromSeconds = ClockInstant.fromSeconds(elapsed, 1.5)
        val fromRational = ClockInstant.fromRational(elapsed, value = 3, timescale = 2)

        assertEquals(1_500_000_000L, fromMillis.nanos)
        assertEquals(fromMillis, fromMicros)
        assertEquals(fromMillis, fromSeconds)
        assertEquals(fromMillis, fromRational)
    }

    @Test
    fun rationalMediaTimeKeepsSubMillisecondPrecision() {
        // 1001/30000 s is one NTSC frame: 33_366_666.6 ns, truncated toward zero.
        val instant = ClockInstant.fromRational(elapsed, value = 1_001, timescale = 30_000)

        assertEquals(33_366_666L, instant?.nanos)
    }

    @Test
    fun invalidMediaTimescaleStaysUnknown() {
        assertNull(ClockInstant.fromRational(elapsed, value = 10, timescale = 0))
        assertNull(ClockInstant.fromRational(elapsed, value = 10, timescale = -1))
    }

    @Test
    fun conversionsRejectOverflowAndNonFiniteValuesInsteadOfClamping() {
        assertFailsWith<IllegalArgumentException> { ClockInstant.fromMillis(elapsed, Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { ClockInstant.fromMicros(elapsed, Long.MIN_VALUE) }
        assertFailsWith<IllegalArgumentException> { ClockInstant.fromSeconds(elapsed, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { ClockInstant.fromSeconds(elapsed, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { ClockInstant.fromSeconds(elapsed, 1e12) }
    }

    @Test
    fun millisecondFloorRoundsTowardNegativeInfinity() {
        assertEquals(1L, ClockInstant(elapsed, 1_999_999).toMillisFloor())
        assertEquals(-1L, ClockInstant(elapsed, -1).toMillisFloor())
    }

    @Test
    fun instantsOnDifferentClocksAreNeverSubtracted() {
        val a = ClockInstant.fromMillis(elapsed, 100)
        val b = ClockInstant.fromMillis(wall, 50)

        assertFalse(a.isComparableTo(b))
        assertNull(a.nanosSince(b))
    }

    @Test
    fun sameKindWithDifferentScopesIsNotComparable() {
        val sessionA = TrackingClockDomain(TrackingClockKind.APPLE_CAPTURE_SESSION_SYNC, scope = "a")
        val sessionB = TrackingClockDomain(TrackingClockKind.APPLE_CAPTURE_SESSION_SYNC, scope = "b")

        assertNull(ClockInstant.fromMillis(sessionA, 10).nanosSince(ClockInstant.fromMillis(sessionB, 5)))
        assertEquals(5_000_000L, ClockInstant.fromMillis(sessionA, 10).nanosSince(ClockInstant.fromMillis(sessionA, 5)))
    }

    @Test
    fun mixedTimestampsAreNeverJoinableEvenWithThemselves() {
        val arkit = TrackingTimestampSemantics.iosArkitFace(sessionScope = "s1")

        assertFalse(arkit.isJoinableWith(arkit))
        assertFalse(arkit.isJoinableWith(TrackingTimestampSemantics.IOS_VISION_PROCESSING_WALL_CLOCK))
    }

    @Test
    fun androidSharedDeliveryTimestampsAreJoinableAcrossModalities() {
        val android = TrackingTimestampSemantics.ANDROID_MEDIAPIPE_SHARED_DELIVERY

        assertTrue(android.isJoinableWith(android))
        assertFalse(android.isJoinableWith(TrackingTimestampSemantics.IOS_VISION_PROCESSING_WALL_CLOCK))
        assertEquals(ClockInstant.fromMillis(elapsed, 42), android.instantOfMillis(42))
    }
}
