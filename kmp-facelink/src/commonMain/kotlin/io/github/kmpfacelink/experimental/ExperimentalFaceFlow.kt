package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.FaceTrackingData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

@ExperimentalFaceLinkApi
public fun Flow<FaceTrackingData>.experimentalFacePackets(
    processorFactory: () -> ExperimentalFaceProcessor,
): Flow<ExperimentalFacePacket> = flow {
    val processor = processorFactory()
    try {
        collect { raw -> emit(processor.process(raw)) }
    } finally {
        processor.resetDynamics()
    }
}
