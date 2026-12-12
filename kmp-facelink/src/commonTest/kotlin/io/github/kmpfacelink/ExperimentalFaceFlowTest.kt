@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.experimentalFacePackets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExperimentalFaceFlowTest {
    @Test
    fun eachCollectionOwnsItsProcessorAndEmitsAtomicFramesInOrder() = runTest {
        val factories = mutableListOf<CountingFaceProducerFactory>()
        val values = listOf(0f, 1f, 0.75f)
        val raw = flow {
            for ((index, value) in values.withIndex()) {
                emit(experimentalTestFrame(100L + index * 33, mapOf(LEFT_BLINK to value)))
                yield()
            }
        }
        val packets = raw.experimentalFacePackets {
            val factory = CountingFaceProducerFactory()
            factories += factory
            selectedProcessor(factory)
        }
        assertTrue(factories.isEmpty())
        val first = async { packets.toList() }
        val second = async { packets.toList() }
        val firstRun = first.await()
        val secondRun = second.await()
        assertEquals(listOf(3, 3), factories.map { it.calls })
        assertEquals(listOf(1, 1), factories.map { it.instances })
        for (run in listOf(firstRun, secondRun)) {
            assertEquals(listOf(1uL, 2uL, 3uL), run.map { it.observationSequence })
            assertEquals(listOf(true, false, false), run.map { it.processing.dynamicsReset })
            assertEquals(values, run.map { it.raw.blendShapes[LEFT_BLINK] })
            for (packet in run) {
                val candidate = assertNotNull(packet.candidateReceipt)
                assertEquals(packet.raw.timestampMs, candidate.identity.timestampMs)
                assertEquals(packet.raw.blendShapes, candidate.estimator)
                assertEquals(packet.processedBlendShapes, packet.publishedBlendShapes)
            }
        }
        assertEquals(firstRun.map { it.processedBlendShapes }, secondRun.map { it.processedBlendShapes })
    }

    @Test
    fun cancelJoinAndRecollectClearsDynamicsAndUsesOneActiveSourceCollector() = runTest {
        var activeCollectors = 0
        var maxCollectors = 0
        val processors = mutableListOf<ExperimentalFaceProcessor>()
        val received = CompletableDeferred<ExperimentalFacePacket>()
        val raw = flow {
            activeCollectors++
            maxCollectors = maxOf(maxCollectors, activeCollectors)
            try {
                emit(experimentalTestFrame(100))
                awaitCancellation()
            } finally {
                activeCollectors--
            }
        }
        val packets = raw.experimentalFacePackets {
            selectedProcessor(CountingFaceProducerFactory()).also { processors += it }
        }
        val initial = launch { packets.collect { received.complete(it) } }
        assertEquals(1uL, received.await().observationSequence)
        assertEquals(1, activeCollectors)
        initial.cancelAndJoin()
        assertEquals(0, activeCollectors)

        val continued = processors.single().process(experimentalTestFrame(133, mapOf(LEFT_BLINK to 1f)))
        assertTrue(continued.processing.dynamicsReset)
        assertEquals(mapOf(LEFT_BLINK to 0.2f), continued.processedBlendShapes)

        val replacement = packets.first()
        assertEquals(1uL, replacement.observationSequence)
        assertEquals(100L, assertNotNull(replacement.candidateReceipt).identity.timestampMs)
        assertTrue(replacement.processing.dynamicsReset)
        assertEquals(2, processors.size)
        assertEquals(1, maxCollectors)
        assertEquals(0, activeCollectors)
    }
}
