package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.model.CandidateObservationProducerFactory
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSemanticIntent

@ExperimentalFaceLinkApi
public enum class ExperimentalProcessingMode { BASELINE, SHADOW, SELECTED }

@ExperimentalFaceLinkApi
public class ExperimentalPersonalBinding(
    public val profileTag: String,
    context: PersonalFaceCalibrationContext,
    public val profile: PersonalFaceCalibration,
) {
    public val context: PersonalFaceCalibrationContext = context.copy(epoch = context.epoch.snapshot())

    init {
        require(profileTag.isNotBlank()) { "profileTag must not be blank" }
        require(profile.matchesFittingContext(this.context)) {
            "personal binding must match the profile fitting context"
        }
    }
}

@ExperimentalFaceLinkApi
@Suppress("LongParameterList") // The source, selection, and temporal settings identify one processing configuration.
public class ExperimentalFaceProcessingConfig(
    public val configurationId: String,
    public val mode: ExperimentalProcessingMode,
    selectionPolicy: CandidateSelectionPolicy = CandidateSelectionPolicy.DEFAULT_OFF,
    public val temporal: ExperimentalTemporalConfig = ExperimentalTemporalConfig(ExperimentalTemporalAlgorithm.NONE),
    public val personalBinding: ExperimentalPersonalBinding? = null,
    producerFactories: List<CandidateObservationProducerFactory> = emptyList(),
) {
    public val selectionPolicy: CandidateSelectionPolicy = CandidateSelectionPolicy(selectionPolicy.routes)
    internal val producerFactories: List<CandidateObservationProducerFactory> = producerFactories.toList()

    init {
        require(configurationId.isNotBlank()) { "configurationId must not be blank" }
        if (mode == ExperimentalProcessingMode.BASELINE) {
            require(
                personalBinding == null && this.producerFactories.isEmpty() &&
                    this.selectionPolicy.routes.isEmpty() && temporal.algorithm == ExperimentalTemporalAlgorithm.NONE,
            ) { "baseline requires no binding, factories, routes, or temporal smoothing" }
        }
        validateRoutes()
    }

    private fun validateRoutes() {
        val profileFactories = personalBinding?.let { it.profile.producersFor(it.context) }.orEmpty()
        val descriptors = (producerFactories + profileFactories).map { it.descriptor }
        val byId = descriptors.associateBy { it.producerId }
        require(descriptors.size == byId.size) { "candidate producer IDs must be unique" }
        for ((target, route) in selectionPolicy.routes) {
            val descriptor = requireNotNull(byId[route.producerId]) {
                "unknown candidate producer: ${route.producerId}"
            }
            require(
                descriptor.semanticIntent == CandidateSemanticIntent.CANONICAL_ALTERNATIVE_CANDIDATE &&
                    descriptor.proposedTarget == target,
            ) { "candidate producer ${route.producerId} cannot target ${target.arKitName}" }
        }
    }
}
