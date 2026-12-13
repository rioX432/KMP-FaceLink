package io.github.kmpfacelink

import io.github.kmpfacelink.model.SmoothingConfig
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val EXIT_OK = 0
private const val EXIT_FAILED = 1
private const val EXIT_USAGE = 2
private const val OVERWRITE_FLAG = "--overwrite"
private const val POSITIONAL_ARGS = 4
private const val ARM_SUFFIX = ".arm.jsonl"

/** Baseline: the production desktop estimator, raw. */
internal const val ARM_ONNX_IMAGE = "facelink-onnx-image"

/** The same configuration in a second, independent instance: must agree with the baseline (parity). */
internal const val ARM_ONNX_IMAGE_RERUN = "facelink-onnx-image-rerun"

/** A real changed filter: the production live EMA smoother at its default config over the same estimates. */
internal const val ARM_ONNX_IMAGE_EMA = "facelink-onnx-image-ema"

/** The paced asynchronous lane, which cannot run here and is written as UNAVAILABLE. */
internal const val ARM_LIVE_STREAM = "facelink-live-stream"

internal val SAME_INPUT_ARMS: List<FaceLinkArmSpec> = listOf(
    FaceLinkArmSpec(ARM_ONNX_IMAGE, null),
    FaceLinkArmSpec(ARM_ONNX_IMAGE_RERUN, null),
    FaceLinkArmSpec(ARM_ONNX_IMAGE_EMA, SmoothingConfig.Ema()),
)

/**
 * Usage: `<manifest.json> <frames.rgba> <out-dir> <implementation-source-sha> [--overwrite]`.
 *
 * The manifest must already have passed `same_input_contract.py`; the pixels are verified against its hashes
 * here before any inference. Writes one `facelink-arm-stream/1` file per arm into `<out-dir>`, named
 * `<arm-id>.arm.jsonl`. Nothing is written when any arm fails, and existing files are replaced only with
 * `--overwrite`.
 */
public fun main(args: Array<String>) {
    exitProcess(sameInputReplayMain(args))
}

internal fun sameInputReplayMain(args: Array<String>): Int {
    val overwrite = args.size == POSITIONAL_ARGS + 1 && args[POSITIONAL_ARGS] == OVERWRITE_FLAG
    if (args.size != POSITIONAL_ARGS && !overwrite) {
        System.err.println("usage: SameInputReplayMain <manifest> <frames> <out-dir> <source-sha> [$OVERWRITE_FLAG]")
        return EXIT_USAGE
    }
    return try {
        val clip = parseSameInputManifest(File(args[0]).readBytes())
        val frames = loadDecodedFrames(clip, File(args[1]).readBytes())
        val outDir = File(args[2]).also { it.mkdirs() }
        val outputs = SAME_INPUT_ARMS.associate { spec ->
            spec.armId to runFaceLinkArm(clip, frames, spec, args[3])
        } + (ARM_LIVE_STREAM to liveStreamUnavailableArm(clip, ARM_LIVE_STREAM, args[3]))
        val targets = outputs.keys.associateWith { File(outDir, "$it$ARM_SUFFIX") }
        targets.values.firstOrNull { it.exists() && !overwrite }?.let {
            throw IOException("$it exists; pass $OVERWRITE_FLAG to replace it")
        }
        outputs.forEach { (armId, rows) ->
            writeAtomically(targets.getValue(armId), rows.joinToString("\n", postfix = "\n"))
        }
        EXIT_OK
    } catch (error: IllegalArgumentException) {
        System.err.println("same-input replay failed: ${error.message}")
        EXIT_FAILED
    } catch (error: IllegalStateException) {
        System.err.println("same-input replay failed: ${error.message}")
        EXIT_FAILED
    } catch (error: IOException) {
        System.err.println("same-input replay failed: ${error.message}")
        EXIT_FAILED
    }
}
