@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm.Enrollment
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm.Mapping
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.calibration.PersonalProfileChannelRefusal
import io.github.kmpfacelink.calibration.PersonalProfileCommitResult
import io.github.kmpfacelink.calibration.PersonalProfileEnrollment
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus
import io.github.kmpfacelink.calibration.PersonalProfileLifecycle
import io.github.kmpfacelink.calibration.PersonalProfileObservation
import io.github.kmpfacelink.calibration.PersonalProfileOffer
import io.github.kmpfacelink.calibration.PersonalProfileRefusal
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantCalibrationClock
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Cohort
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Frame
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Person
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Protocol
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Stratum
import kotlin.math.abs
import kotlin.random.Random

/**
 * Matched synthetic replay of the personal-calibration arms that exist (#1042). Synthetic, not human qualification.
 *
 * For every protocol, person and arm the same enrollment frames go through the production
 * [PersonalProfileLifecycle] (opt-in, bounded enrollment, validated commit, export), the exported text is imported
 * into a fresh lifecycle for a later session of the same configuration, and the same evaluation frames are applied.
 * A refused commit, a refused import or a fallback scores the untouched baseline, exactly what a consumer would get.
 * Protocols and cohorts are reported separately and never pooled. The decision rule below is predeclared.
 */
internal object PersonalReplayComparison {
    const val LABEL: String = "synthetic, not human qualification"

    /** Predeclared: smallest mean paired MAE reduction (VARIED cohort) that counts as meaningful. */
    const val MEANINGFUL_IMPROVEMENT: Double = 0.02

    /** Predeclared: largest MAE increase tolerated for any person, cohort or stratum (non-inferiority margin). */
    const val NON_INFERIORITY_MARGIN: Double = 0.01

    const val BOOTSTRAP_RESAMPLES: Int = 2_000
    const val CONFIDENCE: Double = 0.95
    const val PROFILE_TTL_MS: Long = 7L * DAY_MS
    const val LATER_SESSION_DELAY_MS: Long = DAY_MS
    const val EXPIRED_SESSION_DELAY_MS: Long = 8L * DAY_MS

    class Arm(val id: String, val calibration: PersonalFaceCalibrationArm?)

    /** The arms that exist on master: none, #1026's comparison set (its own test list) and the default. */
    val ARMS: List<Arm> = listOf(
        Arm("none", null),
        Arm("neutral-only linear (#1026)", PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.Linear)),
        Arm(
            "neutral-only power e500 (#1026)",
            PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.PowerCurve(SQUARE_ROOT_PERMILLE)),
        ),
        Arm("neutral+activation linear (default #1019/#1020)", PersonalFaceCalibrationArm.DEFAULT),
        Arm(
            "neutral+activation power e500 (#1026)",
            PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, Mapping.PowerCurve(SQUARE_ROOT_PERMILLE)),
        ),
        Arm(
            "neutral+activation power e2000 (#1026)",
            PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, Mapping.PowerCurve(SQUARE_PERMILLE)),
        ),
    )

    /** One person under one protocol and arm. */
    class PersonRun(
        val person: Person,
        val protocol: Protocol,
        val arm: Arm,
        val commitRefusal: PersonalProfileRefusal?,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal>,
        val committedChannels: Set<BlendShape>,
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus>,
        val storageBytes: Int?,
        val mae: Double,
        val maeByStratum: Map<Stratum, Double>,
        val calibratedFraction: Double,
        val noFaceOutputsEmpty: Boolean,
        val cameraChangeRefusal: PersonalProfileRefusal?,
        val expiredRefusal: PersonalProfileRefusal?,
        val refusedSessionsMatchBaseline: Boolean,
    ) {
        val committed: Boolean get() = arm.calibration != null && commitRefusal == null
    }

    /** One held-expression panel person enrolled under one protocol and calibration arm (no later session). */
    class PanelRun(
        val person: PersonalReplayHeldPanel.Person,
        val protocol: Protocol,
        val arm: Arm,
        val result: EnrollmentResult,
    )

    class Report(
        val seed: Int,
        val persons: List<Person>,
        val runs: List<PersonRun>,
        val panelRuns: List<PanelRun>,
    ) {
        fun run(person: Person, protocol: Protocol, arm: Arm): PersonRun =
            runs.single { it.person === person && it.protocol === protocol && it.arm === arm }
    }

    /** Runs the replay for [seed]; [PersonalReplayScenario.SEED] is the original, exploratory seed. */
    fun run(seed: Int = PersonalReplayScenario.SEED): Report {
        val persons = PersonalReplayScenario.persons(seed)
        val runs = PersonalReplayScenario.PROTOCOLS.flatMap { protocol ->
            persons.flatMap { person ->
                val enrollment = PersonalReplayScenario.enrollment(person, protocol)
                val evaluation = PersonalReplayScenario.evaluation(person)
                ARMS.map { arm -> runPerson(person, protocol, arm, enrollment, evaluation) }
            }
        }
        val panel = PersonalReplayHeldPanel.persons(seed)
        val panelRuns = PersonalReplayScenario.PROTOCOLS.flatMap { protocol ->
            panel.flatMap { person ->
                val takes = PersonalReplayHeldPanel.enrollment(person, protocol)
                val epoch = epoch(ENROLLMENT_SESSION, WIDTH, HEIGHT, person.spec.channels)
                ARMS.mapNotNull { arm ->
                    val calibration = arm.calibration ?: return@mapNotNull null
                    PanelRun(person, protocol, arm, enroll(person.id, person.spec.channels, calibration, takes, epoch))
                }
            }
        }
        return Report(seed, persons, runs, panelRuns)
    }

    private class Clock(var now: Long) : ParticipantCalibrationClock {
        override fun nowEpochMs(): Long = now
    }

    private fun runPerson(
        person: Person,
        protocol: Protocol,
        arm: Arm,
        enrollment: PersonalReplayScenario.Enrollment,
        evaluation: List<Frame>,
    ): PersonRun {
        val channels = PersonalReplayScenario.CHANNELS
        val commit = arm.calibration?.let { enroll(person.id, channels, it, enrollment, ENROLLMENT_EPOCH) }
        val text = commit?.text
        val later = Clock(START_EPOCH_MS + LATER_SESSION_DELAY_MS)
        val restored = restoredLifecycle(later, text)
        restored.bindRuntime(context(person.id, LATER_EPOCH))
        val outputs = evaluation.map { frame -> restored.apply(observation(LATER_EPOCH, frame)) }
        val scored = score(evaluation, outputs.map { it.values })
        val cameraChange = refusalIn(person, text, START_EPOCH_MS + LATER_SESSION_DELAY_MS, CAMERA_CHANGED_EPOCH)
        val expired = refusalIn(person, text, START_EPOCH_MS + EXPIRED_SESSION_DELAY_MS, LATER_EPOCH)
        return PersonRun(
            person = person,
            protocol = protocol,
            arm = arm,
            commitRefusal = commit?.refusal,
            refusedChannels = commit?.refusedChannels.orEmpty(),
            committedChannels = commit?.committedChannels.orEmpty(),
            heldExpression = commit?.heldExpression.orEmpty(),
            storageBytes = text?.encodeToByteArray()?.size,
            mae = scored.overall,
            maeByStratum = scored.byStratum,
            calibratedFraction = outputs.count { it.calibrated.isNotEmpty() }.toDouble() /
                evaluation.count { it.observed != null },
            noFaceOutputsEmpty = evaluation.indices.filter { evaluation[it].observed == null }
                .all { outputs[it].values.isEmpty() },
            cameraChangeRefusal = cameraChange.first,
            expiredRefusal = expired.first,
            refusedSessionsMatchBaseline = cameraChange.second && expired.second,
        )
    }

    /**
     * What the production lifecycle's commit returned: the exported text and committed channels when it committed,
     * or the refusal; per-channel refusals and held-expression statuses as the commit reported them.
     */
    class EnrollmentResult(
        val text: String?,
        val refusal: PersonalProfileRefusal?,
        val committedChannels: Set<BlendShape>,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal>,
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus>,
    )

    private fun enroll(
        personId: String,
        channels: List<BlendShape>,
        arm: PersonalFaceCalibrationArm,
        takes: PersonalReplayScenario.Enrollment,
        epoch: TrackingContextEpoch,
    ): EnrollmentResult {
        val lifecycle = PersonalProfileLifecycle(Clock(START_EPOCH_MS), PROFILE_TTL_MS)
        lifecycle.optIn()
        val context = context(personId, epoch)
        val source = PersonalFaceCalibrationSource.ESTIMATOR
        check(lifecycle.beginEnrollment(context, source, arm, channels.toSet()) == null)
        val enrollment = checkNotNull(lifecycle.enrollment)
        check(enrollment.beginNeutral() == null)
        offerAll(enrollment, takes.neutral, epoch)
        for ((shape, take) in takes.activation) {
            check(enrollment.beginActivation(shape) == null)
            offerAll(enrollment, take, epoch)
        }
        return when (val result = lifecycle.commit()) {
            is PersonalProfileCommitResult.Refused ->
                EnrollmentResult(null, result.reason, emptySet(), result.refusedChannels, result.heldExpression)
            is PersonalProfileCommitResult.Committed -> EnrollmentResult(
                text = checkNotNull(lifecycle.exportProfile()),
                refusal = null,
                committedChannels = result.record.ranges.keys,
                refusedChannels = result.refusedChannels,
                heldExpression = result.heldExpression,
            )
        }
    }

    private fun offerAll(enrollment: PersonalProfileEnrollment, take: List<Frame>, epoch: TrackingContextEpoch) {
        for (frame in take) {
            check(enrollment.offer(observation(epoch, frame)) == PersonalProfileOffer.ACCEPTED)
        }
        enrollment.endTake()
    }

    private fun restoredLifecycle(clock: Clock, text: String?): PersonalProfileLifecycle {
        val lifecycle = PersonalProfileLifecycle(clock, PROFILE_TTL_MS)
        lifecycle.optIn()
        if (text != null) check(lifecycle.importProfile(text) == null) { "a fresh export imports" }
        return lifecycle
    }

    /**
     * Imports [text] in a later session, then binds [epoch] at [nowMs]: the refusal it gets, and whether its output is
     * the exact baseline.
     */
    private fun refusalIn(
        person: Person,
        text: String?,
        nowMs: Long,
        epoch: TrackingContextEpoch,
    ): Pair<PersonalProfileRefusal?, Boolean> {
        val clock = Clock(START_EPOCH_MS + LATER_SESSION_DELAY_MS)
        val lifecycle = restoredLifecycle(clock, text)
        clock.now = nowMs
        val refusal = lifecycle.bindRuntime(context(person.id, epoch))
        val frame = observation(epoch, PROBE_FRAME) as PersonalProfileObservation.Face
        val output = lifecycle.apply(frame)
        return refusal to (output.values == frame.input.estimator && output.calibrated.isEmpty())
    }

    private class Scored(val overall: Double, val byStratum: Map<Stratum, Double>)

    private fun score(frames: List<Frame>, outputs: List<Map<BlendShape, Float>>): Scored {
        val errors = LinkedHashMap<Stratum, MutableList<Double>>()
        for ((index, frame) in frames.withIndex()) {
            if (frame.observed == null) continue
            for (shape in PersonalReplayScenario.CHANNELS) {
                val output = checkNotNull(outputs[index][shape]) { "a tracked channel never disappears" }
                errors.getOrPut(frame.stratum) { ArrayList() } += abs(output - frame.truth.getValue(shape))
            }
        }
        return Scored(errors.values.flatten().average(), errors.mapValues { it.value.average() })
    }

    private fun observation(epoch: TrackingContextEpoch, frame: Frame): PersonalProfileObservation {
        val observed = frame.observed ?: return PersonalProfileObservation.NoFace(frame.timestampMs)
        val width = (epoch.inputWidth as Known).value
        val height = (epoch.inputHeight as Known).value
        val identity = CandidateInputIdentity(epoch.epochId, 0u, 0, frame.timestampMs)
        return PersonalProfileObservation.Face(
            epoch,
            CandidateObservationInput(identity, observed, emptyList(), width, height),
        )
    }

    private fun context(personId: String, epoch: TrackingContextEpoch) = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding("replay-$personId"),
        epoch = epoch,
        processingRevision = 0u,
        preprocessingId = "synthetic-raw-v1",
    )

    private fun epoch(
        session: String,
        width: Int,
        height: Int,
        channels: List<BlendShape> = PersonalReplayScenario.CHANNELS,
    ) = TrackingContextEpoch(
        epochId = 1u,
        sessionInstanceId = SessionInstanceId(session),
        estimator = EstimatorArtifact(FaceTrackingBackend.MEDIAPIPE, Known("synthetic"), Known(SYNTHETIC_MODEL_SHA256)),
        platform = PlatformIdentity("synthetic", Known("synthetic"), Known("synthetic"), Known("face")),
        runningMode = Known(InferenceRunningMode.VIDEO),
        resolvedDelegate = Known("CPU"),
        inputWidth = Known(width),
        inputHeight = Known(height),
        mirroredBeforeInference = Known(false),
        configuredTransforms = emptyList(),
        activeBlendShapes = channels.toSet(),
    )

    // ---- Statistics ----

    /** Paired improvement (baseline MAE minus arm MAE) per person; positive means the arm is closer to truth. */
    fun improvements(report: Report, protocol: Protocol, arm: Arm, cohort: Cohort, stratum: Stratum? = null) =
        report.persons.filter { it.cohort == cohort }.map { person ->
            val none = report.run(person, protocol, ARMS.first())
            val candidate = report.run(person, protocol, arm)
            if (stratum == null) {
                none.mae - candidate.mae
            } else {
                none.maeByStratum.getValue(stratum) - candidate.maeByStratum.getValue(stratum)
            }
        }

    /** Percentile bootstrap confidence interval of the mean, seeded so the report is reproducible. */
    fun bootstrapInterval(values: List<Double>, seed: Int): Pair<Double, Double> {
        val random = Random(seed)
        val means = DoubleArray(BOOTSTRAP_RESAMPLES) {
            (values.indices).sumOf { values[random.nextInt(values.size)] } / values.size
        }.sorted()
        val tail = (1.0 - CONFIDENCE) / 2.0
        val low = means[(tail * (BOOTSTRAP_RESAMPLES - 1)).toInt()]
        val high = means[((1.0 - tail) * (BOOTSTRAP_RESAMPLES - 1)).toInt()]
        return low to high
    }

    private const val SQUARE_ROOT_PERMILLE = 500
    private const val SQUARE_PERMILLE = 2_000
    private const val START_EPOCH_MS = 1_700_000_000_000L
    private const val SYNTHETIC_MODEL_SHA256 = "5f7e1c0a3d2b4e6f8a9c0b1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f"
    private const val WIDTH = 640
    private const val HEIGHT = 480
    private const val CAMERA_CHANGED_WIDTH = 1280
    private const val CAMERA_CHANGED_HEIGHT = 720

    private const val ENROLLMENT_SESSION = "replay-enrollment-session"
    private val ENROLLMENT_EPOCH = epoch(ENROLLMENT_SESSION, WIDTH, HEIGHT)
    private val LATER_EPOCH = epoch("replay-later-session", WIDTH, HEIGHT)
    private val CAMERA_CHANGED_EPOCH =
        epoch("replay-camera-changed-session", CAMERA_CHANGED_WIDTH, CAMERA_CHANGED_HEIGHT)
    private val PROBE_FRAME = Frame(
        timestampMs = 0L,
        truth = PersonalReplayScenario.CHANNELS.associateWith { 0.0 },
        observed = PersonalReplayScenario.CHANNELS.associateWith { PROBE_VALUE },
        stratum = Stratum.REST,
    )
    private const val PROBE_VALUE = 0.3f
}

private const val DAY_MS: Long = 86_400_000L
