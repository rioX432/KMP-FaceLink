package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.util.BlendShapeCategory
import io.github.kmpfacelink.util.category
import kotlin.math.PI
import kotlin.math.abs

/**
 * Per-channel One Euro filter driven by the actual source timestamps (TIMESTAMP_CATEGORY_V1).
 *
 * Unlike the legacy smoothers, state is kept per present channel in Double precision, the
 * derivative is taken from the previous raw value, a channel that goes missing loses its state,
 * and a per-channel gap longer than [resetGapMs] re-seeds from the current raw value.
 * No prediction is applied. Callers must reject non-finite, out-of-range, duplicate and
 * regressed input before calling [smooth]; this class does not normalize invalid input.
 *
 * @param config Category parameters, shared with the legacy category-aware smoother.
 * @param resetGapMs A gap strictly greater than this re-seeds a channel; equality filters normally.
 */
internal class TimestampAwareOneEuro(
    private val config: SmoothingConfig.CategoryAware,
    private val resetGapMs: Long = DEFAULT_RESET_GAP_MS,
) {
    private val states = HashMap<BlendShape, ChannelState>()

    init {
        require(resetGapMs >= 0L) { "resetGapMs must be non-negative: $resetGapMs" }
    }

    /** Returns a fresh map holding only the channels present in [data]. */
    fun smooth(data: BlendShapeData, timestampMs: Long): BlendShapeData {
        // A channel absent from this frame loses its history so it re-seeds when it returns.
        states.keys.retainAll(data.keys)

        val result = HashMap<BlendShape, Float>(data.size)
        for ((shape, rawFloat) in data) {
            val raw = rawFloat.toDouble()
            val previous = states[shape]
            val next = if (previous == null || timestampMs - previous.timestampMs > resetGapMs) {
                ChannelState(raw, raw, 0.0, timestampMs)
            } else {
                advance(shape, previous, raw, timestampMs)
            }
            states[shape] = next
            result[shape] = next.filtered.toFloat()
        }
        return result
    }

    /** Clears every channel, e.g. after no-face or a context change. */
    fun reset() {
        states.clear()
    }

    private fun advance(shape: BlendShape, previous: ChannelState, raw: Double, timestampMs: Long): ChannelState {
        val params = shape.category().toParams()
        val dt = (timestampMs - previous.timestampMs) / MILLIS_PER_SECOND
        require(dt > 0.0) { "timestamps must be strictly increasing: ${previous.timestampMs} -> $timestampMs" }
        val rawDerivative = (raw - previous.raw) / dt
        val dAlpha = smoothingFactor(dt, params.dCutoff)
        val derivative = dAlpha * rawDerivative + (1.0 - dAlpha) * previous.derivative
        val cutoff = params.minCutoff + params.beta * abs(derivative)
        val alpha = smoothingFactor(dt, cutoff)
        val filtered = alpha * raw + (1.0 - alpha) * previous.filtered
        return ChannelState(raw, filtered, derivative, timestampMs)
    }

    private fun smoothingFactor(dt: Double, cutoff: Double): Double {
        val r = 2.0 * PI * cutoff * dt
        return r / (1.0 + r)
    }

    private fun BlendShapeCategory.toParams(): FilterParams {
        val c = when (this) {
            BlendShapeCategory.MOUTH -> config.mouthConfig
            BlendShapeCategory.EYE -> config.eyeConfig
            BlendShapeCategory.BROW -> config.browConfig
            BlendShapeCategory.CHEEK -> config.cheekConfig
            BlendShapeCategory.JAW -> config.jawConfig
            BlendShapeCategory.NOSE, BlendShapeCategory.OTHER -> config.otherConfig
        }
        return FilterParams(c.minCutoff.toDouble(), c.beta.toDouble(), c.dCutoff.toDouble())
    }

    private data class ChannelState(
        val raw: Double,
        val filtered: Double,
        val derivative: Double,
        val timestampMs: Long,
    )

    private data class FilterParams(val minCutoff: Double, val beta: Double, val dCutoff: Double)

    internal companion object {
        /** Proposed default; not a tuned optimum. */
        const val DEFAULT_RESET_GAP_MS: Long = 250L
        private const val MILLIS_PER_SECOND = 1000.0
    }
}
