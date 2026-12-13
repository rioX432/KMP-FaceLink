package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.model.BlendShape
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Deterministic synthetic persons, enrollment protocols and later-session performances for the personal-profile
 * matched replay (#1042). Synthetic, not human qualification.
 *
 * Each synthetic person has, per channel, an estimator response `observed = rest + gain * truth ^ gamma + noise`
 * (clamped to 0..1) whose rest offset, gain and curvature differ by person and by side, plus a small change between
 * the enrollment session and the later session. This generator decides what any arm can gain: an arm that removes
 * offset and gain error is favored by construction. The replay checks the lifecycle plumbing, matched inputs and
 * failure modes; it is not evidence that any arm helps a real person.
 */
internal object PersonalReplayScenario {
    const val SEED: Int = 1042
    const val FRAME_MS: Long = 33L
    const val NOISE_STD: Double = 0.02
    const val VARIED_PERSONS: Int = 12
    const val ACCURATE_PERSONS: Int = 4
    const val HELD_NEUTRAL_PERSONS: Int = 4
    const val HELD_NEUTRAL_JAW: Double = 0.6

    val CHANNELS: List<BlendShape> = listOf(BlendShape.EYE_BLINK_LEFT, BlendShape.EYE_BLINK_RIGHT, BlendShape.JAW_OPEN)

    /** Separately reported populations; never pooled. */
    enum class Cohort(val description: String) {
        VARIED("varied rest/gain/curvature per side"),
        ACCURATE("estimator already matches truth (calibration can only cost)"),
        HELD_NEUTRAL("jaw held open at 0.6 through the neutral take (enrollment negative)"),
    }

    /** Evaluation strata, scored separately. */
    enum class Stratum { REST, BLINK, WINK, SPEECH, HELD, NO_FACE, DRIFT }

    class ChannelModel(val rest: Double, val gain: Double, val gamma: Double) {
        fun observe(truth: Double, noise: Double, drift: Double = 0.0): Double =
            (rest + drift + gain * truth.pow(gamma) + noise).coerceIn(0.0, 1.0)
    }

    class Person(
        val id: String,
        val cohort: Cohort,
        val enrollmentSession: Map<BlendShape, ChannelModel>,
        val laterSession: Map<BlendShape, ChannelModel>,
        val seed: Int,
    )

    /** One enrollment protocol: a neutral take, then one activation take per channel (none when 0). */
    class Protocol(val id: String, val neutralMs: Long, val activationMs: Long) {
        val enrollmentSeconds: Long get() = (neutralMs + activationMs * CHANNELS.size) / MS_PER_SECOND
    }

    val PROTOCOLS: List<Protocol> = listOf(
        Protocol("P1s", neutralMs = 1_000L, activationMs = 0L),
        Protocol("P30s", neutralMs = 12_000L, activationMs = 6_000L),
        Protocol("P90s", neutralMs = 30_000L, activationMs = 20_000L),
    )

    /** One frame: [observed] null means no face. [truth] is what an ideal output would be. */
    class Frame(
        val timestampMs: Long,
        val truth: Map<BlendShape, Double>,
        val observed: Map<BlendShape, Float>?,
        val stratum: Stratum,
    )

    class Enrollment(val neutral: List<Frame>, val activation: Map<BlendShape, List<Frame>>)

    /** Canonical description of every constant above for [seed], hashed into the report. */
    fun configuration(seed: Int = SEED): String = buildString {
        append("seed=$seed;frameMs=$FRAME_MS;noise=$NOISE_STD;")
        append("persons=$VARIED_PERSONS/$ACCURATE_PERSONS/$HELD_NEUTRAL_PERSONS;heldJaw=$HELD_NEUTRAL_JAW;")
        append("rest=$REST_MIN..$REST_MAX;gainMin=$GAIN_MIN;gamma=$GAMMA_MIN..$GAMMA_MAX;")
        append("laterRest=+-$LATER_REST_SHIFT;laterGain=x$LATER_GAIN_MIN..$LATER_GAIN_MAX;")
        append("protocols=${PROTOCOLS.joinToString { "${it.id}:${it.neutralMs}/${it.activationMs}" }};")
        append("script=${SEGMENTS.joinToString { "${it.first}:${it.second}" }};drift=$DRIFT_MAX;")
        append("blink=$BLINK_MS/$SPONTANEOUS_BLINK_PERIOD_MS;ramp=$ACTIVATION_RAMP_MS")
    }

    /** The existing cohorts for [seed]; [SEED] is the original, exploratory seed. */
    fun persons(seed: Int = SEED): List<Person> {
        val random = Random(seed)
        val varied = (0 until VARIED_PERSONS).map { variedPerson("varied-$it", Cohort.VARIED, random, seed + it) }
        val accurate = (0 until ACCURATE_PERSONS).map { index ->
            val ideal = CHANNELS.associateWith { ChannelModel(rest = 0.0, gain = 1.0, gamma = 1.0) }
            Person("accurate-$index", Cohort.ACCURATE, ideal, ideal, seed + ACCURATE_SEED_OFFSET + index)
        }
        val held = (0 until HELD_NEUTRAL_PERSONS).map {
            variedPerson("held-neutral-$it", Cohort.HELD_NEUTRAL, random, seed + HELD_SEED_OFFSET + it)
        }
        return varied + accurate + held
    }

    /** One enrollment-session channel model from the generator's ranges (draw order: rest, gain, curvature). */
    fun drawModel(random: Random): ChannelModel {
        val rest = random.nextDouble(REST_MIN, REST_MAX)
        return ChannelModel(rest, random.nextDouble(GAIN_MIN, 1.0 - rest), random.nextDouble(GAMMA_MIN, GAMMA_MAX))
    }

    private fun variedPerson(id: String, cohort: Cohort, random: Random, personSeed: Int): Person {
        val enrollment = CHANNELS.associateWith { drawModel(random) }
        val later = enrollment.mapValues { (_, model) ->
            val rest = (model.rest + random.nextDouble(-LATER_REST_SHIFT, LATER_REST_SHIFT)).coerceAtLeast(0.0)
            val gain = (model.gain * random.nextDouble(LATER_GAIN_MIN, LATER_GAIN_MAX)).coerceAtMost(1.0 - rest)
            ChannelModel(rest, gain, model.gamma)
        }
        return Person(id, cohort, enrollment, later, personSeed)
    }

    /** Enrollment-session takes for [protocol]; every arm receives exactly these frames. */
    fun enrollment(person: Person, protocol: Protocol): Enrollment {
        val held = if (person.cohort == Cohort.HELD_NEUTRAL) {
            mapOf(BlendShape.JAW_OPEN to HELD_NEUTRAL_JAW)
        } else {
            emptyMap()
        }
        return takes(CHANNELS, held, person.enrollmentSession, person.seed, protocol)
    }

    /**
     * A neutral take with each channel in [held] held at its truth for the whole take (spontaneous blinks still
     * occur on top), then one activation take per channel in [channels] order, in which no channel is held. Noise is
     * seeded by [noiseSeed] and [protocol], so every arm receives exactly these frames.
     */
    fun takes(
        channels: List<BlendShape>,
        held: Map<BlendShape, Double>,
        models: Map<BlendShape, ChannelModel>,
        noiseSeed: Int,
        protocol: Protocol,
    ): Enrollment {
        val noise = Gaussian(noiseSeed * PROTOCOLS.size + PROTOCOLS.indexOf(protocol))
        val neutral = frames(0L, protocol.neutralMs) { time ->
            restTruth(channels, time).mapValues { (shape, value) -> maxOf(value, held[shape] ?: 0.0) }
        }.map { observe(models, it, noise) }
        var start = protocol.neutralMs + TAKE_GAP_MS
        val activation = LinkedHashMap<BlendShape, List<Frame>>()
        if (protocol.activationMs > 0L) {
            for (shape in channels) {
                val takeStart = start
                activation[shape] = frames(takeStart, protocol.activationMs) { time ->
                    restTruth(channels, time) + (shape to hold(time - takeStart, protocol.activationMs))
                }.map { observe(models, it, noise) }
                start += protocol.activationMs + TAKE_GAP_MS
            }
        }
        return Enrollment(neutral, activation)
    }

    // Truth at rest for [channels], in their order: spontaneous blinks on the blink channels, zero elsewhere.
    private fun restTruth(channels: List<BlendShape>, time: Long): Map<BlendShape, Double> {
        val blinks = spontaneousBlinks(time)
        return channels.associateWith { blinks[it] ?: 0.0 }
    }

    /** The later-session performance, identical for every arm and protocol. */
    fun evaluation(person: Person): List<Frame> {
        val noise = Gaussian(person.seed + EVALUATION_SEED_OFFSET)
        val frames = ArrayList<Frame>()
        var segmentStart = 0L
        for ((stratum, durationMs) in SEGMENTS) {
            val start = segmentStart
            for (time in start until start + durationMs step FRAME_MS) {
                frames += evaluationFrame(person, stratum, time, time - start, noise)
            }
            segmentStart += durationMs
        }
        return frames
    }

    private fun evaluationFrame(person: Person, stratum: Stratum, time: Long, offset: Long, noise: Gaussian): Frame {
        val truth = when (stratum) {
            Stratum.REST, Stratum.DRIFT, Stratum.NO_FACE -> CHANNELS.associateWith { 0.0 }
            Stratum.BLINK -> eyes(peakTrain(offset), peakTrain(offset), 0.0)
            Stratum.WINK -> if (offset < WINK_SWITCH_MS) {
                eyes(peakTrain(offset), 0.0, 0.0)
            } else {
                eyes(0.0, peakTrain(offset - WINK_SWITCH_MS), 0.0)
            }
            Stratum.SPEECH -> eyes(0.0, 0.0, SPEECH_PEAK * HALF * (1.0 - cos(2.0 * PI * offset / SPEECH_PERIOD_MS)))
            Stratum.HELD -> eyes(HELD_EYES, HELD_EYES, HELD_JAW)
        }
        val drift = if (stratum == Stratum.DRIFT) DRIFT_MAX * offset / DRIFT_DURATION_MS else 0.0
        if (stratum == Stratum.NO_FACE) return Frame(time, truth, null, stratum)
        val observed = truth.mapValues { (shape, value) ->
            person.laterSession.getValue(shape).observe(value, noise.next(), drift).toFloat()
        }
        return Frame(time, truth, observed, stratum)
    }

    private fun observe(models: Map<BlendShape, ChannelModel>, frame: Frame, noise: Gaussian): Frame {
        val observed = frame.truth.mapValues { (shape, value) -> models.getValue(shape).observe(value, noise.next()) }
        return Frame(frame.timestampMs, frame.truth, observed.mapValues { it.value.toFloat() }, frame.stratum)
    }

    private fun frames(startMs: Long, durationMs: Long, truth: (Long) -> Map<BlendShape, Double>): List<Frame> =
        (startMs until startMs + durationMs step FRAME_MS).map { Frame(it, truth(it), null, Stratum.REST) }

    private fun eyes(left: Double, right: Double, jaw: Double): Map<BlendShape, Double> =
        mapOf(BlendShape.EYE_BLINK_LEFT to left, BlendShape.EYE_BLINK_RIGHT to right, BlendShape.JAW_OPEN to jaw)

    // Natural blinks during enrollment: both eyes, one every SPONTANEOUS_BLINK_PERIOD_MS.
    private fun spontaneousBlinks(time: Long): Map<BlendShape, Double> {
        val phase = (time % SPONTANEOUS_BLINK_PERIOD_MS) - SPONTANEOUS_BLINK_START_MS
        val value = peak(phase)
        return mapOf(BlendShape.EYE_BLINK_LEFT to value, BlendShape.EYE_BLINK_RIGHT to value)
    }

    private fun peakTrain(offset: Long): Double = peak(offset % PEAK_PERIOD_MS - PEAK_START_MS)

    private fun peak(phaseMs: Long): Double {
        if (phaseMs <= 0L || phaseMs >= BLINK_MS) return 0.0
        return HALF * (1.0 - cos(2.0 * PI * phaseMs / BLINK_MS))
    }

    // A held maximal activation with short ramps at both ends.
    private fun hold(offset: Long, durationMs: Long): Double = when {
        offset < ACTIVATION_RAMP_MS -> offset.toDouble() / ACTIVATION_RAMP_MS
        offset > durationMs - ACTIVATION_RAMP_MS -> (durationMs - offset).toDouble() / ACTIVATION_RAMP_MS
        else -> 1.0
    }.coerceIn(0.0, 1.0)

    /** Seeded Box-Muller Gaussian noise. */
    private class Gaussian(seed: Int) {
        private val random = Random(seed)

        fun next(): Double {
            val u1 = random.nextDouble().coerceAtLeast(Double.MIN_VALUE)
            val u2 = random.nextDouble()
            return NOISE_STD * sqrt(-2.0 * ln(u1)) * sin(2.0 * PI * u2)
        }
    }

    private const val MS_PER_SECOND = 1_000L
    private const val REST_MIN = 0.02
    private const val REST_MAX = 0.30
    private const val GAIN_MIN = 0.45
    private const val GAMMA_MIN = 0.6
    private const val GAMMA_MAX = 1.6
    private const val LATER_REST_SHIFT = 0.03
    private const val LATER_GAIN_MIN = 0.9
    private const val LATER_GAIN_MAX = 1.1
    private const val ACCURATE_SEED_OFFSET = 100
    private const val HELD_SEED_OFFSET = 200
    private const val EVALUATION_SEED_OFFSET = 7_919
    private const val TAKE_GAP_MS = 500L
    private const val ACTIVATION_RAMP_MS = 300L
    private const val BLINK_MS = 200L
    private const val SPONTANEOUS_BLINK_PERIOD_MS = 4_000L
    private const val SPONTANEOUS_BLINK_START_MS = 1_500L
    private const val PEAK_PERIOD_MS = 1_000L
    private const val PEAK_START_MS = 300L
    private const val WINK_SWITCH_MS = 4_000L
    private const val SPEECH_PEAK = 0.7
    private const val SPEECH_PERIOD_MS = 500.0
    private const val HELD_EYES = 0.5
    private const val HELD_JAW = 0.6
    private const val DRIFT_MAX = 0.10
    private const val DRIFT_DURATION_MS = 10_000.0
    private const val HALF = 0.5

    /** The 60 s later-session script: stratum and duration in milliseconds. */
    private val SEGMENTS: List<Pair<Stratum, Long>> = listOf(
        Stratum.REST to 8_000L,
        Stratum.BLINK to 8_000L,
        Stratum.WINK to 8_000L,
        Stratum.SPEECH to 10_000L,
        Stratum.HELD to 10_000L,
        Stratum.NO_FACE to 2_000L,
        Stratum.DRIFT to 10_000L,
        Stratum.REST to 4_000L,
    )
}
