package io.github.kmpfacelink.research.temporal

/**
 * One scalar channel sampled at strictly increasing millisecond timestamps.
 *
 * Used to describe both a synthetic ground truth and what a causal smoother emitted for it. The
 * timestamps of a smoother's output are the timestamps of the frames it was actually given, so a
 * dropout shows up as missing samples rather than as invented values.
 */
internal class TimedSignal(timestampsMs: LongArray, values: DoubleArray) {
    val timestampsMs: LongArray = timestampsMs.copyOf()
    val values: DoubleArray = values.copyOf()

    init {
        require(timestampsMs.size == values.size) { "timestamps and values must have the same length" }
        require(timestampsMs.isNotEmpty()) { "a signal needs at least one sample" }
        for (index in 1 until timestampsMs.size) {
            require(timestampsMs[index] > timestampsMs[index - 1]) { "timestamps must be strictly increasing" }
        }
        require(values.all(Double::isFinite)) { "values must be finite" }
    }

    val size: Int get() = values.size

    /** Indices of samples with `fromMs <= timestamp <= toMs`. */
    fun indicesIn(fromMs: Long, toMs: Long): IntRange {
        val first = timestampsMs.indexOfFirst { it >= fromMs }
        val last = timestampsMs.indexOfLast { it <= toMs }
        return if (first < 0 || last < first) IntRange.EMPTY else first..last
    }

    /** Timestamp of the first sample at or after [timeMs], or null when none exists. */
    fun firstTimestampAtOrAfter(timeMs: Long): Long? = timestampsMs.firstOrNull { it >= timeMs }

    /** Returns a signal with the same timestamps and [transform] applied to each value. */
    fun mapValues(transform: (index: Int, value: Double) -> Double): TimedSignal =
        TimedSignal(timestampsMs, DoubleArray(size) { transform(it, values[it]) })
}
