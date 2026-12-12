package io.github.kmpfacelink.model

import io.github.kmpfacelink.util.NEURO_HIDDEN_SIZE

/**
 * Per-session calibration configuration.
 *
 * @property enabled Enable per-session calibration (default: false).
 * @property warmupFrames Number of frames to collect statistics before normalization begins.
 *           During warmup, raw values are passed through unchanged (default: 60 ≈ 2 s at 30 fps).
 * @property rangeDecayRate EMA decay rate applied to the observed min/max range each frame.
 *           A small positive value allows the range to slowly shrink after outliers, recovering
 *           dynamic range over time (default: 0.001).
 */
public data class CalibrationConfig(
    val enabled: Boolean = false,
    val warmupFrames: Int = 60,
    val rangeDecayRate: Float = 0.001f,
)

/**
 * MediaPipe detection confidence thresholds and face count limit.
 *
 * Android (MediaPipe) only — confidence values have no effect on iOS (ARKit).
 *
 * @property minDetectionConfidence Minimum confidence score for face detection to be considered
 *           successful. Must be in 0.0..1.0.
 * @property minTrackingConfidence Minimum confidence score for face tracking to be considered
 *           successful. Must be in 0.0..1.0.
 * @property minPresenceConfidence Minimum confidence score for face presence to be considered
 *           valid. Must be in 0.0..1.0.
 * @property maxFaces Maximum number of faces to detect simultaneously (1–[FaceTrackerConfig.MAX_FACES]).
 *           Android (MediaPipe): fully supported — up to [FaceTrackerConfig.MAX_FACES] faces tracked at once.
 *           iOS (ARKit): ARKit only supports one face; values greater than 1 have no effect.
 *           Default is 1 (single-face mode).
 */
public data class DetectionConfig(
    val minDetectionConfidence: Float = DEFAULT_CONFIDENCE,
    val minTrackingConfidence: Float = DEFAULT_CONFIDENCE,
    val minPresenceConfidence: Float = DEFAULT_CONFIDENCE,
    val maxFaces: Int = 1,
) {
    init {
        require(maxFaces in 1..FaceTrackerConfig.MAX_FACES) {
            "maxFaces must be in 1..${FaceTrackerConfig.MAX_FACES}, was $maxFaces"
        }
        require(minDetectionConfidence in 0f..1f) {
            "minDetectionConfidence must be in 0.0..1.0, was $minDetectionConfidence"
        }
        require(minTrackingConfidence in 0f..1f) {
            "minTrackingConfidence must be in 0.0..1.0, was $minTrackingConfidence"
        }
        require(minPresenceConfidence in 0f..1f) {
            "minPresenceConfidence must be in 0.0..1.0, was $minPresenceConfidence"
        }
    }

    public companion object {
        /** Default MediaPipe confidence threshold. */
        public const val DEFAULT_CONFIDENCE: Float = 0.5f
    }
}

/**
 * Power and thermal management configuration.
 *
 * @property thermalPolicy Policy controlling how the tracker adapts to thermal pressure.
 *           Defaults to [ThermalPolicy.Disabled].
 *           **Ignored when [powerMode] is set** — [PowerMode] provides a higher-level
 *           abstraction that subsumes thermal policy.
 * @property powerMode Power management profile controlling frame rate, thermal adaptation,
 *           idle detection, and battery-aware downgrade. When non-null, overrides [thermalPolicy].
 *           Defaults to null (legacy behavior using [thermalPolicy]).
 * @property lowBatteryThreshold Battery level (0.0–1.0) at which the tracker auto-downgrades
 *           the power mode by one step. Only effective when [powerMode] is set.
 *           Defaults to 0.15 (15%).
 * @property enableIdleDetection Whether to reduce frame rate when the face is stationary.
 *           Only effective when [powerMode] is set. Defaults to true.
 */
public data class PowerConfig(
    val thermalPolicy: ThermalPolicy = ThermalPolicy.Disabled,
    val powerMode: PowerMode? = null,
    val lowBatteryThreshold: Float = DEFAULT_LOW_BATTERY_THRESHOLD,
    val enableIdleDetection: Boolean = true,
) {
    init {
        require(lowBatteryThreshold in 0f..1f) {
            "lowBatteryThreshold must be in 0.0..1.0, was $lowBatteryThreshold"
        }
    }

    public companion object {
        /** Default battery level at which power mode auto-downgrades (15%). */
        public const val DEFAULT_LOW_BATTERY_THRESHOLD: Float = 0.15f
    }
}

/**
 * Performance and resource control configuration.
 *
 * @property analysisWidth Width of the camera analysis stream in pixels. Android only.
 *           Lower values improve performance at the cost of accuracy. Defaults to 640.
 * @property analysisHeight Height of the camera analysis stream in pixels. Android only.
 *           Lower values improve performance at the cost of accuracy. Defaults to 480.
 * @property inferenceDelegate Preferred hardware accelerator for ML model inference.
 *           Android (MediaPipe) and Wasm/Web: controls GPU vs CPU delegate selection.
 *           Has no effect on iOS (ARKit).
 *           Defaults to [InferenceDelegate.AUTO] (GPU with CPU fallback).
 * @property runningMode How the model treats the frame sequence. Android only. The streaming
 *           modes skip face detection while tracking holds, so this changes the output for the
 *           same picture — see [InferenceRunningMode]. Defaults to
 *           [InferenceRunningMode.LIVE_STREAM], which is what a live camera wants; the other two
 *           exist so a recorded take can be re-run under a different mode and compared.
 * @property stopDrainDelayMs Milliseconds to wait after unbinding the camera before closing the
 *           MediaPipe landmarker, allowing any in-flight async detection result to be delivered.
 *           Android only.
 * @property releaseTimeoutMs Maximum milliseconds to wait for the camera analysis executor to
 *           terminate during [io.github.kmpfacelink.api.FaceTracker.release]. Android only.
 */
public data class PerformanceConfig(
    val analysisWidth: Int = DEFAULT_ANALYSIS_WIDTH,
    val analysisHeight: Int = DEFAULT_ANALYSIS_HEIGHT,
    val inferenceDelegate: InferenceDelegate = InferenceDelegate.AUTO,
    val runningMode: InferenceRunningMode = InferenceRunningMode.LIVE_STREAM,
    val stopDrainDelayMs: Long = DEFAULT_STOP_DRAIN_DELAY_MS,
    val releaseTimeoutMs: Long = DEFAULT_RELEASE_TIMEOUT_MS,
) {
    init {
        require(analysisWidth > 0) { "analysisWidth must be positive, was $analysisWidth" }
        require(analysisHeight > 0) { "analysisHeight must be positive, was $analysisHeight" }
    }

    public companion object {
        /** Default camera analysis stream width in pixels. */
        public const val DEFAULT_ANALYSIS_WIDTH: Int = 640

        /** Default camera analysis stream height in pixels. */
        public const val DEFAULT_ANALYSIS_HEIGHT: Int = 480

        /** Default stop-drain delay in milliseconds. */
        public const val DEFAULT_STOP_DRAIN_DELAY_MS: Long = 100L

        /** Default release timeout in milliseconds. */
        public const val DEFAULT_RELEASE_TIMEOUT_MS: Long = 500L
    }
}

/** Opt-in callback-side instrumentation for the local evaluation application. */
public data class PerformanceInstrumentationConfig(
    val enabled: Boolean = false,
    val eventBufferCapacity: Int = DEFAULT_EVENT_BUFFER_CAPACITY,
) {
    init {
        require(eventBufferCapacity > 0) { "eventBufferCapacity must be positive" }
    }

    public companion object {
        public const val DEFAULT_EVENT_BUFFER_CAPACITY: Int = 512
    }
}

/**
 * Configuration for [io.github.kmpfacelink.api.FaceTracker].
 *
 * Settings are organized into nested config objects by concern:
 * - [detectionConfig] — confidence thresholds and face count limit
 * - [powerConfig] — power and thermal management
 * - [performanceConfig] — analysis resolution and resource control
 *
 * Always access settings through these nested objects (e.g. `detectionConfig.maxFaces`)
 * rather than the deprecated top-level convenience accessors.
 *
 * @property smoothingConfig Smoothing filter configuration. Use [SmoothingConfig.None],
 *           [SmoothingConfig.Ema], or [SmoothingConfig.OneEuro].
 * @property enhancerConfig Blend shape enhancer configuration for improving low-accuracy
 *           MediaPipe parameters using geometric landmark calculations.
 *           This experimental path must be enabled explicitly after the application accepts
 *           evidence for its exact runtime context. Defaults to [BlendShapeEnhancerConfig.None].
 *           Android only — ARKit provides semantic blend shapes natively,
 *           so this setting has no effect on iOS.
 * @property calibrationConfig Per-session calibration configuration. See [CalibrationConfig].
 * @property cameraFacing Which camera to use
 * @property modelAssetPath Path to the MediaPipe face landmarker model asset relative to the
 *           Android assets directory. Has no effect on iOS (ARKit). Override to use a custom or
 *           updated model bundle.
 * @property detectionConfig Detection confidence thresholds and face count limit.
 *           See [DetectionConfig].
 * @property powerConfig Power and thermal management configuration. See [PowerConfig].
 * @property performanceConfig Performance and resource control configuration.
 *           See [PerformanceConfig].
 * @property frameSkipConfig Configuration for confidence-guided frame skipping.
 *           When enabled, the tracker evaluates per-frame confidence and movement delta to
 *           decide whether full detection is needed or lightweight interpolation can be used.
 *           Skipped frames emit interpolated data instead of being dropped, maintaining smooth
 *           output while reducing compute. See [FrameSkipConfig].
 * @property activeBlendShapes Subset of [BlendShape] values to include in tracking output.
 *           Only the specified blend shapes are emitted in [io.github.kmpfacelink.model.FaceTrackingData];
 *           unselected shapes are excluded from the map, reducing serialization and network cost
 *           for applications that only need a subset of the 52 ARKit parameters.
 *           Defaults to all 52 blend shapes (no filtering).
 * @property performanceInstrumentation Opt-in local measurement events. Disabled by default and
 *           does not alter face values. iOS reports callback-side KMP boundaries only.
 */
public data class FaceTrackerConfig(
    val smoothingConfig: SmoothingConfig = SmoothingConfig.Ema(),
    val enhancerConfig: BlendShapeEnhancerConfig = BlendShapeEnhancerConfig.None,
    val calibrationConfig: CalibrationConfig = CalibrationConfig(),
    val cameraFacing: CameraFacing = CameraFacing.FRONT,
    val modelAssetPath: String = "models/face_landmarker_v2_with_blendshapes.task",
    val detectionConfig: DetectionConfig = DetectionConfig(),
    val powerConfig: PowerConfig = PowerConfig(),
    val performanceConfig: PerformanceConfig = PerformanceConfig(),
    val frameSkipConfig: FrameSkipConfig = FrameSkipConfig(),
    val activeBlendShapes: Set<BlendShape> = ALL_BLEND_SHAPES,
    val performanceInstrumentation: PerformanceInstrumentationConfig =
        PerformanceInstrumentationConfig(),
) {
    init {
        require(activeBlendShapes.isNotEmpty()) {
            "activeBlendShapes must not be empty"
        }
    }

    // ── Deprecated delegating accessors (use nested config objects instead) ──

    /** @see DetectionConfig.maxFaces */
    @Deprecated(
        message = "Use detectionConfig.maxFaces instead",
        replaceWith = ReplaceWith("detectionConfig.maxFaces"),
        level = DeprecationLevel.WARNING,
    )
    public val maxFaces: Int get() = detectionConfig.maxFaces

    /** @see DetectionConfig.minDetectionConfidence */
    @Deprecated(
        message = "Use detectionConfig.minDetectionConfidence instead",
        replaceWith = ReplaceWith("detectionConfig.minDetectionConfidence"),
        level = DeprecationLevel.WARNING,
    )
    public val minDetectionConfidence: Float get() = detectionConfig.minDetectionConfidence

    /** @see DetectionConfig.minTrackingConfidence */
    @Deprecated(
        message = "Use detectionConfig.minTrackingConfidence instead",
        replaceWith = ReplaceWith("detectionConfig.minTrackingConfidence"),
        level = DeprecationLevel.WARNING,
    )
    public val minTrackingConfidence: Float get() = detectionConfig.minTrackingConfidence

    /** @see DetectionConfig.minPresenceConfidence */
    @Deprecated(
        message = "Use detectionConfig.minPresenceConfidence instead",
        replaceWith = ReplaceWith("detectionConfig.minPresenceConfidence"),
        level = DeprecationLevel.WARNING,
    )
    public val minPresenceConfidence: Float get() = detectionConfig.minPresenceConfidence

    /** @see PowerConfig.thermalPolicy */
    @Deprecated(
        message = "Use powerConfig.thermalPolicy instead",
        replaceWith = ReplaceWith("powerConfig.thermalPolicy"),
        level = DeprecationLevel.WARNING,
    )
    public val thermalPolicy: ThermalPolicy get() = powerConfig.thermalPolicy

    /** @see PowerConfig.powerMode */
    @Deprecated(
        message = "Use powerConfig.powerMode instead",
        replaceWith = ReplaceWith("powerConfig.powerMode"),
        level = DeprecationLevel.WARNING,
    )
    public val powerMode: PowerMode? get() = powerConfig.powerMode

    /** @see PowerConfig.lowBatteryThreshold */
    @Deprecated(
        message = "Use powerConfig.lowBatteryThreshold instead",
        replaceWith = ReplaceWith("powerConfig.lowBatteryThreshold"),
        level = DeprecationLevel.WARNING,
    )
    public val lowBatteryThreshold: Float get() = powerConfig.lowBatteryThreshold

    /** @see PowerConfig.enableIdleDetection */
    @Deprecated(
        message = "Use powerConfig.enableIdleDetection instead",
        replaceWith = ReplaceWith("powerConfig.enableIdleDetection"),
        level = DeprecationLevel.WARNING,
    )
    public val enableIdleDetection: Boolean get() = powerConfig.enableIdleDetection

    /** @see PerformanceConfig.analysisWidth */
    @Deprecated(
        message = "Use performanceConfig.analysisWidth instead",
        replaceWith = ReplaceWith("performanceConfig.analysisWidth"),
        level = DeprecationLevel.WARNING,
    )
    public val analysisWidth: Int get() = performanceConfig.analysisWidth

    /** @see PerformanceConfig.analysisHeight */
    @Deprecated(
        message = "Use performanceConfig.analysisHeight instead",
        replaceWith = ReplaceWith("performanceConfig.analysisHeight"),
        level = DeprecationLevel.WARNING,
    )
    public val analysisHeight: Int get() = performanceConfig.analysisHeight

    /** @see PerformanceConfig.inferenceDelegate */
    @Deprecated(
        message = "Use performanceConfig.inferenceDelegate instead",
        replaceWith = ReplaceWith("performanceConfig.inferenceDelegate"),
        level = DeprecationLevel.WARNING,
    )
    public val inferenceDelegate: InferenceDelegate get() = performanceConfig.inferenceDelegate

    /** @see PerformanceConfig.stopDrainDelayMs */
    @Deprecated(
        message = "Use performanceConfig.stopDrainDelayMs instead",
        replaceWith = ReplaceWith("performanceConfig.stopDrainDelayMs"),
        level = DeprecationLevel.WARNING,
    )
    public val stopDrainDelayMs: Long get() = performanceConfig.stopDrainDelayMs

    /** @see PerformanceConfig.releaseTimeoutMs */
    @Deprecated(
        message = "Use performanceConfig.releaseTimeoutMs instead",
        replaceWith = ReplaceWith("performanceConfig.releaseTimeoutMs"),
        level = DeprecationLevel.WARNING,
    )
    public val releaseTimeoutMs: Long get() = performanceConfig.releaseTimeoutMs

    public companion object {
        /** Maximum number of faces that can be tracked simultaneously. */
        public const val MAX_FACES: Int = 4

        /** Default camera analysis stream width in pixels. */
        public const val DEFAULT_ANALYSIS_WIDTH: Int = 640

        /** Default camera analysis stream height in pixels. */
        public const val DEFAULT_ANALYSIS_HEIGHT: Int = 480
    }
}

/**
 * Smoothing filter configuration.
 */
public sealed class SmoothingConfig {
    /** No smoothing applied. */
    public data object None : SmoothingConfig()

    /**
     * Exponential Moving Average filter.
     * @param alpha Smoothing factor (0.0–1.0). Higher = less smoothing.
     */
    public data class Ema(val alpha: Float = 0.5f) : SmoothingConfig() {
        init {
            require(alpha in 0f..1f) { "alpha must be in 0.0..1.0, was $alpha" }
        }
    }

    /**
     * One Euro adaptive low-pass filter.
     * @param minCutoff Minimum cutoff frequency in Hz (lower = more smoothing at rest)
     * @param beta Speed coefficient (higher = less lag during fast movements)
     * @param dCutoff Derivative cutoff frequency in Hz
     * @param predictionMs Prediction horizon in milliseconds. When > 0, the filter
     *        extrapolates the filtered value forward using the smoothed derivative:
     *        `predicted = filtered + derivative * (predictionMs / 1000)`.
     *        Useful for reducing perceived latency in remote tracking scenarios.
     *        Default is 0 (no prediction).
     */
    public data class OneEuro(
        val minCutoff: Float = 1.0f,
        val beta: Float = 0.007f,
        val dCutoff: Float = 1.0f,
        val predictionMs: Float = 0f,
    ) : SmoothingConfig() {
        init {
            require(minCutoff > 0f) { "minCutoff must be positive, was $minCutoff" }
            require(beta >= 0f) { "beta must be non-negative, was $beta" }
            require(dCutoff > 0f) { "dCutoff must be positive, was $dCutoff" }
            require(predictionMs >= 0f) { "predictionMs must be non-negative, was $predictionMs" }
        }
    }

    /**
     * Category-aware One Euro filter that applies different smoothing parameters per
     * facial region. Fast-moving regions (mouth, jaw) use higher cutoff frequencies for
     * lower lag; slow-moving regions (brow, cheek) use lower cutoff frequencies for
     * heavier jitter suppression.
     *
     * @param mouthConfig One Euro params for mouth blend shapes.
     * @param eyeConfig One Euro params for eye blend shapes.
     * @param browConfig One Euro params for brow blend shapes.
     * @param cheekConfig One Euro params for cheek blend shapes.
     * @param jawConfig One Euro params for jaw blend shapes.
     * @param otherConfig One Euro params for nose and other blend shapes.
     */
    public data class CategoryAware(
        val mouthConfig: OneEuro = OneEuro(minCutoff = 3.0f, beta = 0.01f),
        val eyeConfig: OneEuro = OneEuro(minCutoff = 2.0f, beta = 0.008f),
        val browConfig: OneEuro = OneEuro(minCutoff = 1.0f, beta = 0.005f),
        val cheekConfig: OneEuro = OneEuro(minCutoff = 0.8f, beta = 0.005f),
        val jawConfig: OneEuro = OneEuro(minCutoff = 1.5f, beta = 0.007f),
        val otherConfig: OneEuro = OneEuro(),
    ) : SmoothingConfig()

    /**
     * N-euro Predictor smoothing filter with hand-constructed default weights.
     *
     * The forward pass has the shape of a pruned N-BEATS network (2 blocks: trend +
     * seasonality), but the weights it ships with are not learned. The trend block forecasts a
     * normalized exponentially weighted average of the last `windowSize + 1` samples (each older
     * sample weighted 0.6 times the next newer one) and the seasonality block is all zeros, so
     * the filter behaves as a finite-window exponentially weighted average. It has the same
     * jitter/lag tradeoff as other averaging filters; there is no measured evidence that it
     * outperforms EMA or One Euro, and this configuration offers no way to load trained weights.
     *
     * The window counts samples, not time: frame timestamps are ignored, so the window spans a
     * different duration at a different or irregular frame rate. Each channel passes through
     * unsmoothed until its window has filled, and output is clamped to 0..1.
     * See docs/research/neuro-predictor-smoothing.md for the research background.
     *
     * @param windowSize Number of past frames in the lookback buffer. Total input to the
     *        network is windowSize + 1 (including the current frame). Default: 8. Must be between
     *        [MIN_NEURO_WINDOW_SIZE] and 31 (the hidden layer has 32 units, one per input frame).
     */
    public data class NeuroPredictive(
        val windowSize: Int = DEFAULT_NEURO_WINDOW_SIZE,
    ) : SmoothingConfig() {
        init {
            require(windowSize >= MIN_NEURO_WINDOW_SIZE) {
                "windowSize must be >= $MIN_NEURO_WINDOW_SIZE, was $windowSize"
            }
            // The default weights pass each of the windowSize + 1 inputs through its own hidden unit,
            // so the window cannot exceed the fixed hidden layer width.
            require(windowSize <= MAX_NEURO_WINDOW_SIZE) {
                "windowSize must be <= $MAX_NEURO_WINDOW_SIZE, was $windowSize"
            }
        }

        public companion object {
            /** Default lookback window size (8 past frames). */
            public const val DEFAULT_NEURO_WINDOW_SIZE: Int = 8

            /** Minimum lookback window size. */
            public const val MIN_NEURO_WINDOW_SIZE: Int = 2

            /** Maximum lookback window size: windowSize + 1 inputs must fit the hidden layer width. */
            internal const val MAX_NEURO_WINDOW_SIZE: Int = NEURO_HIDDEN_SIZE - 1
        }
    }

    /**
     * 1D Kalman filter with constant-velocity model for blend shape smoothing.
     *
     * Maintains per-blend-shape state (position + velocity) and a 2x2 covariance
     * matrix. Provides optional multi-frame prediction by iterating the state
     * transition forward.
     *
     * @param processNoise Process noise covariance (Q). Controls how much the filter
     *        trusts the motion model versus the measurements. Higher values make the
     *        filter more responsive but less smooth. Default: 0.001.
     * @param measurementNoise Measurement noise covariance (R). Controls how much
     *        the filter trusts the raw observations. Higher values produce heavier
     *        smoothing. Default: 0.1.
     * @param predictionFrames Number of extra state-transition steps to project the
     *        estimate forward after the Kalman update. Useful for reducing perceived
     *        latency. 0 means no look-ahead. Default: 0.
     */
    public data class Kalman(
        val processNoise: Float = DEFAULT_PROCESS_NOISE,
        val measurementNoise: Float = DEFAULT_MEASUREMENT_NOISE,
        val predictionFrames: Int = 0,
    ) : SmoothingConfig() {
        init {
            require(processNoise > 0f) { "processNoise must be positive, was $processNoise" }
            require(measurementNoise > 0f) {
                "measurementNoise must be positive, was $measurementNoise"
            }
            require(predictionFrames >= 0) {
                "predictionFrames must be non-negative, was $predictionFrames"
            }
        }

        public companion object {
            /** Default process noise covariance. */
            public const val DEFAULT_PROCESS_NOISE: Float = 0.001f

            /** Default measurement noise covariance. */
            public const val DEFAULT_MEASUREMENT_NOISE: Float = 0.1f
        }
    }
}

/**
 * Camera facing direction.
 */
public enum class CameraFacing {
    /** Front-facing (selfie) camera. Supported on both Android and iOS. */
    FRONT,

    /** Rear camera. Supported on Android only; the iOS ARKit implementation uses the front camera. */
    BACK,
}
