package io.github.kmpfacelink.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Three-consumer fake sequences for shared-camera per-consumer leases (#982 R02 / #983). */
class SharedFrameFanoutTest {

    @Test
    fun frameReturnsForReuseOnceAfterEveryConsumerCompletes() {
        val harness = Harness()

        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        harness.completeAll(timestampMs = 10)

        assertEquals(listOf(1 to true), harness.endings)
    }

    @Test
    fun mixedSynchronousSkipAndAsynchronousCompletionReusesTheFrame() {
        val harness = Harness()
        harness.consumers[0].completeSynchronously = true
        harness.consumers[1].skipSynchronously = true

        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        assertTrue(harness.endings.isEmpty())
        harness.consumers[2].registration.complete(10)

        assertEquals(listOf(1 to true), harness.endings)
    }

    @Test
    fun throwingConsumerDoesNotStopTheOthersAndDropsTheFrame() {
        val harness = Harness()
        harness.consumers[1].throwOnFrame = true

        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        harness.consumers[0].registration.complete(10)
        harness.consumers[2].registration.complete(10)

        assertEquals(listOf(1, 1, 1), harness.consumers.map { it.received.size })
        assertEquals(listOf(1 to false), harness.endings)
    }

    @Test
    fun duplicateCompletionIsIdempotent() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)

        harness.consumers[0].registration.complete(10)
        harness.consumers[0].registration.complete(10)
        harness.consumers[1].registration.complete(10)

        assertTrue(harness.endings.isEmpty())
        harness.consumers[2].registration.complete(10)
        assertEquals(listOf(1 to true), harness.endings)
        assertEquals(1L, harness.fanout.stats().consumerOutcomes.unmatchedCallbacks)
    }

    @Test
    fun missingCallbackIsSupersededByTheConsumersNewerResult() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        harness.fanout.deliver(harness.payload(2), timestampMs = 20)
        harness.consumers[0].registration.complete(10)
        harness.consumers[1].registration.complete(10)

        // Consumer 2 never reports frame 1 (dropped by its detector) but completes frame 2.
        harness.completeAll(timestampMs = 20)

        assertEquals(setOf(1 to false, 2 to true), harness.endings.toSet())
        assertEquals(2, harness.endings.size)
    }

    @Test
    fun sustainedOverloadKeepsOutstandingFramesBoundedAndEndsEachOnce() {
        val harness = Harness()

        repeat(OVERLOAD_FRAMES) { index -> harness.fanout.deliver(harness.payload(index), timestampMs = index + 1L) }
        val retained = harness.fanout.stats().outstandingFrames
        harness.fanout.shutdown()

        assertEquals(MAX_OUTSTANDING, retained)
        assertEquals(OVERLOAD_FRAMES, harness.endings.size)
        assertEquals(OVERLOAD_FRAMES, harness.endings.map { it.first }.toSet().size)
        assertTrue(harness.endings.none { it.second })
    }

    @Test
    fun equalMillisecondFrameIsNotDeliveredAndCannotCollide() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)

        val delivered = harness.fanout.deliver(harness.payload(2), timestampMs = 10)

        assertFalse(delivered)
        assertEquals(listOf(2 to true), harness.endings)
        assertEquals(listOf(1), harness.consumers.map { it.received.size }.distinct())
        assertSame(harness.payload(1), harness.consumers[0].registration.peek(10))
    }

    @Test
    fun completionOrderDoesNotAffectFrameIdentity() {
        for (order in permutations(listOf(0, 1, 2))) {
            val harness = Harness()
            harness.fanout.deliver(harness.payload(1), timestampMs = 10)
            harness.fanout.deliver(harness.payload(2), timestampMs = 20)

            for (index in order) harness.consumers[index].registration.complete(20)
            for (index in order.reversed()) harness.consumers[index].registration.complete(10)

            assertEquals(setOf(1 to false, 2 to true), harness.endings.toSet(), "order $order")
            assertEquals(2, harness.endings.size, "order $order")
        }
    }

    @Test
    fun unregisteredConsumerStopsReceivingAndItsPendingLeaseTerminates() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        harness.consumers[0].registration.complete(10)
        harness.consumers[1].registration.complete(10)

        harness.consumers[2].registration.unregister()
        harness.consumers[2].registration.unregister()
        harness.fanout.deliver(harness.payload(2), timestampMs = 20)

        assertEquals(listOf(1 to false), harness.endings)
        assertEquals(1, harness.consumers[2].received.size)
        assertEquals(2, harness.fanout.stats().consumers)
    }

    @Test
    fun repeatedRegisterUnregisterDoesNotAccumulateConsumers() {
        val harness = Harness(consumerCount = 0)

        repeat(RESTART_CYCLES) { harness.fanout.register { _, _ -> }.unregister() }
        val consumer = FakeConsumer()
        consumer.registration = harness.fanout.register(consumer)
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)

        assertEquals(1, harness.fanout.stats().consumers)
        assertEquals(1, consumer.received.size)
    }

    @Test
    fun shutdownDropsOutstandingFramesAndRefusesNewWork() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)

        harness.fanout.shutdown()
        harness.fanout.shutdown()
        val delivered = harness.fanout.deliver(harness.payload(2), timestampMs = 20)
        harness.consumers[0].registration.complete(10)

        assertEquals(listOf(1 to false, 2 to true), harness.endings)
        assertFalse(delivered)
        assertFailsWith<IllegalStateException> { harness.fanout.register { _, _ -> } }
    }

    @Test
    fun peekReturnsThePayloadOnlyWhileTheConsumerLeaseIsPending() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)

        val before = harness.consumers[0].registration.peek(10)
        harness.consumers[0].registration.complete(10)
        val after = harness.consumers[0].registration.peek(10)

        assertSame(harness.payload(1), before)
        assertNull(after)
        assertSame(harness.payload(1), harness.consumers[1].registration.peek(10))
    }

    @Test
    fun sourceClosesExactlyOnceOnEveryPath() {
        val harness = Harness()
        harness.consumers[0].throwOnFrame = true
        val closes = mutableMapOf<Int, Int>()
        val close: (Int) -> Unit = { closes[it] = (closes[it] ?: 0) + 1 }

        harness.fanout.deliverFromSource(1, convert = { harness.payload(it) }, timestampMs = { 10L }, close = close)
        harness.fanout.deliverFromSource(2, convert = { null }, timestampMs = { 20L }, close = close)
        assertFailsWith<IllegalStateException> {
            harness.fanout.deliverFromSource(
                source = 3,
                convert = { error("convert failed") },
                timestampMs = { 30L },
                close = close,
            )
        }

        assertEquals(mapOf(1 to 1, 2 to 1, 3 to 1), closes)
    }

    @Test
    fun statsReportAggregateCountsOnly() {
        val harness = Harness()
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        harness.consumers[0].registration.complete(10)
        harness.consumers[1].registration.skip(10)
        harness.consumers[2].registration.fail(10)

        val stats = harness.fanout.stats()

        assertEquals(1L, stats.framesDelivered)
        assertEquals(1L, stats.framesDropped)
        assertEquals(1L, stats.consumerOutcomes.completed)
        assertEquals(1L, stats.consumerOutcomes.skipped)
        assertEquals(1L, stats.consumerOutcomes.failed)
        assertEquals(0, stats.outstandingFrames)
    }

    @Test
    fun registrationAcceptsOnlyFramesDeliveredWhileItIsRegistered() {
        val harness = Harness(consumerCount = 0)
        val previous = harness.fanout.register { _, _ -> }
        harness.fanout.deliver(harness.payload(1), timestampMs = 10)
        previous.unregister()
        val current = harness.fanout.register { _, _ -> }
        harness.fanout.deliver(harness.payload(2), timestampMs = 20)

        assertFalse(current.isCurrent(10))
        assertTrue(current.isCurrent(20))
        assertFalse(previous.isCurrent(20))
    }

    private companion object {
        const val MAX_OUTSTANDING = 4
        const val OVERLOAD_FRAMES = 40
        const val RESTART_CYCLES = 5

        fun permutations(items: List<Int>): List<List<Int>> =
            if (items.size <= 1) {
                listOf(items)
            } else {
                items.flatMap { head -> permutations(items - head).map { listOf(head) + it } }
            }
    }

    private class Payload(val id: Int)

    private class FakeConsumer : SharedFrameConsumer<Payload> {
        lateinit var registration: SharedFrameRegistration<Payload>
        val received = mutableListOf<Long>()
        var completeSynchronously = false
        var skipSynchronously = false
        var throwOnFrame = false

        override fun onFrame(payload: Payload, timestampMs: Long) {
            received += timestampMs
            check(!throwOnFrame) { "consumer failed" }
            if (completeSynchronously) registration.complete(timestampMs)
            if (skipSynchronously) registration.skip(timestampMs)
        }
    }

    private class Harness(consumerCount: Int = 3) {
        val endings = mutableListOf<Pair<Int, Boolean>>()
        private val ended = mutableSetOf<Payload>()
        private val payloads = mutableMapOf<Int, Payload>()
        val fanout = SharedFrameFanout<Payload>(MAX_OUTSTANDING) { payload, reusable ->
            check(ended.add(payload)) { "payload ${payload.id} ended twice" }
            endings += payload.id to reusable
        }
        val consumers = List(consumerCount) { FakeConsumer() }

        init {
            consumers.forEach { it.registration = fanout.register(it) }
        }

        fun payload(id: Int): Payload = payloads.getOrPut(id) { Payload(id) }

        fun completeAll(timestampMs: Long) {
            consumers.forEach { it.registration.complete(timestampMs) }
        }
    }
}
