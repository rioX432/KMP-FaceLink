package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.ChannelModel
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Protocol
import kotlin.random.Random

/**
 * The held-expression panel of the personal-profile replay (#1042), fixed in the pre-registration of the
 * person-relative held-expression check. Synthetic, not human qualification.
 *
 * It widens held expressions beyond the existing cohort's jaw at 0.6: eyes, one eye, jaw, smiles, one smile and cheek
 * puff, including held truths below 0.5, plus honest persons for false refusals. Each person enrolls one
 * three-channel group, so every protocol keeps its duration and the lifecycle's sample bound. Persons are drawn
 * from their own random stream with the existing generator's ranges, so the existing cohorts are unchanged.
 * A channel is held only through the neutral take, as in the existing held-neutral cohort.
 */
internal object PersonalReplayHeldPanel {
    val EYES_JAW: List<BlendShape> = PersonalReplayScenario.CHANNELS
    val SMILE_CHEEK: List<BlendShape> =
        listOf(BlendShape.MOUTH_SMILE_LEFT, BlendShape.MOUTH_SMILE_RIGHT, BlendShape.CHEEK_PUFF)

    const val PERSONS_PER_HELD_SPEC: Int = 3
    const val HONEST_PERSONS_PER_GROUP: Int = 6

    /** One kind of panel person: an enrolled channel group and the truths held through its neutral take. */
    class Spec(val id: String, val channels: List<BlendShape>, val held: Map<BlendShape, Double>) {
        val persons: Int get() = if (held.isEmpty()) HONEST_PERSONS_PER_GROUP else PERSONS_PER_HELD_SPEC
    }

    val SPECS: List<Spec> = listOf(
        Spec("held-eyes-0.4", EYES_JAW, both(BlendShape.EYE_BLINK_LEFT, BlendShape.EYE_BLINK_RIGHT, EYES_LOW)),
        Spec("held-eyes-0.7", EYES_JAW, both(BlendShape.EYE_BLINK_LEFT, BlendShape.EYE_BLINK_RIGHT, EYES_HIGH)),
        Spec("held-left-eye-0.45", EYES_JAW, mapOf(BlendShape.EYE_BLINK_LEFT to ONE_SIDED)),
        Spec("held-jaw-0.3", EYES_JAW, mapOf(BlendShape.JAW_OPEN to JAW_LOW)),
        Spec("held-smile-0.35", SMILE_CHEEK, smiles(SMILE_LOW)),
        Spec("held-smile-0.6", SMILE_CHEEK, smiles(SMILE_HIGH)),
        Spec("held-left-smile-0.45", SMILE_CHEEK, mapOf(BlendShape.MOUTH_SMILE_LEFT to ONE_SIDED)),
        Spec("held-cheek-puff-0.4", SMILE_CHEEK, mapOf(BlendShape.CHEEK_PUFF to PUFF_LOW)),
        Spec("held-cheek-puff-0.75", SMILE_CHEEK, mapOf(BlendShape.CHEEK_PUFF to PUFF_HIGH)),
        Spec("honest-eyes-jaw", EYES_JAW, emptyMap()),
        Spec("honest-smile-cheek", SMILE_CHEEK, emptyMap()),
    )

    class Person(val id: String, val spec: Spec, val models: Map<BlendShape, ChannelModel>, val seed: Int)

    /** Panel persons for [seed], from a random stream separate from the existing cohorts'. */
    fun persons(seed: Int): List<Person> {
        val random = Random(seed + MODEL_STREAM_OFFSET)
        var index = 0
        return SPECS.flatMap { spec ->
            (0 until spec.persons).map { number ->
                val models = spec.channels.associateWith { PersonalReplayScenario.drawModel(random) }
                Person("${spec.id}-$number", spec, models, seed + PERSON_SEED_OFFSET + index++)
            }
        }
    }

    /** Enrollment-session takes for [protocol]; every arm receives exactly these frames. */
    fun enrollment(person: Person, protocol: Protocol): PersonalReplayScenario.Enrollment =
        PersonalReplayScenario.takes(person.spec.channels, person.spec.held, person.models, person.seed, protocol)

    /** Canonical description of the panel, hashed into the report with the generator configuration. */
    fun configuration(): String = buildString {
        append("panel=")
        append(
            SPECS.joinToString { spec ->
                val held = spec.held.entries.joinToString("+") { "${it.key.arKitName}@${it.value}" }
                "${spec.id}:${spec.channels.joinToString("+") { it.arKitName }}:$held:x${spec.persons}"
            },
        )
        append(";panelStreams=+$MODEL_STREAM_OFFSET/+$PERSON_SEED_OFFSET")
    }

    private fun both(first: BlendShape, second: BlendShape, value: Double) = mapOf(first to value, second to value)

    private fun smiles(value: Double) = both(BlendShape.MOUTH_SMILE_LEFT, BlendShape.MOUTH_SMILE_RIGHT, value)

    private const val EYES_LOW = 0.4
    private const val EYES_HIGH = 0.7
    private const val ONE_SIDED = 0.45
    private const val JAW_LOW = 0.3
    private const val SMILE_LOW = 0.35
    private const val SMILE_HIGH = 0.6
    private const val PUFF_LOW = 0.4
    private const val PUFF_HIGH = 0.75
    private const val MODEL_STREAM_OFFSET = 5_000
    private const val PERSON_SEED_OFFSET = 1_000
}
