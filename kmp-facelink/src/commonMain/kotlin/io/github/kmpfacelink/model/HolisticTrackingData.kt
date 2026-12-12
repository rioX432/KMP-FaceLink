package io.github.kmpfacelink.model

/**
 * Combined tracking data from face, hand, and body trackers.
 *
 * Each emission is driven by one modality's new result; other modalities are included only when a
 * recent result lies within the SDK's bounded temporal-join window, otherwise they are null. Each
 * included modality keeps its own timestamp.
 *
 * Null fields indicate that the corresponding modality is disabled in [HolisticTrackerConfig], is not
 * currently active (failed, stalled or not started), had no result close enough in time, or that no
 * subject was detected for that modality.
 *
 * @property face Face tracking data, or null if face tracking is disabled or no face detected
 * @property hand Hand tracking data, or null if hand tracking is disabled or no hands detected
 * @property body Body tracking data, or null if body tracking is disabled or no bodies detected
 * @property arm Fused arm tracking data from body pose and hand tracker, or null if
 *           [HolisticTrackerConfig.fuseBodyAndHandArm] is disabled or no arm data is available
 * @property timestampMs Latest timestamp, in milliseconds, among the included modalities. Modalities
 *           may use different clocks (see each modality's data), so compare it only with values from
 *           the same tracker and platform.
 * @property activeModalities Set of modalities that are enabled and actively producing data
 * @property thermalState Current device thermal state at the time of this frame.
 */
public data class HolisticTrackingData(
    val face: FaceTrackingData?,
    val hand: HandTrackingData?,
    val body: BodyTrackingData?,
    val arm: ArmTrackingData? = null,
    val timestampMs: Long,
    val activeModalities: Set<TrackingModality>,
    val thermalState: ThermalState = ThermalState.NOMINAL,
) {
    /** Whether any modality is actively tracking a subject. */
    public val isTracking: Boolean
        get() = (face?.isTracking == true) ||
            (hand?.isTracking == true) ||
            (body?.isTracking == true)

    public companion object {
        /**
         * Returns a "nothing detected" data instance with the given active modalities.
         */
        public fun notTracking(
            activeModalities: Set<TrackingModality> = emptySet(),
            timestampMs: Long = 0L,
        ): HolisticTrackingData = HolisticTrackingData(
            face = null,
            hand = null,
            body = null,
            arm = null,
            timestampMs = timestampMs,
            activeModalities = activeModalities,
        )
    }
}
