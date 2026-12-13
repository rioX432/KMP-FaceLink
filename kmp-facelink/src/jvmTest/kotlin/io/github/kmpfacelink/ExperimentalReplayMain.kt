@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

private const val EXIT_OK = 0
private const val EXIT_FAILED = 1
private const val EXIT_USAGE = 2
private const val OVERWRITE_FLAG = "--overwrite"
private const val POSITIONAL_ARGS = 4

/**
 * Usage: `<canonical-input.jsonl> <output.jsonl> <implementation-source-sha> <original-input-sha256> [--overwrite]`.
 *
 * The input must be the canonical snapshot written by `validate_replay_input.py`; a header declaring
 * `facelink-live-smoother-replay/1` selects the live-smoother runner, anything else the experimental processor.
 * The SHA-256 is that of the original bytes so both implementations stamp the same identity. Nothing is written
 * when any row fails, the output is never the input, and an existing output is replaced only with `--overwrite`,
 * through a same-directory temporary file so a failed run cannot truncate a previous report.
 */
public fun main(args: Array<String>) {
    exitProcess(replayMain(args))
}

/** Returns the process exit code so tests can assert failure without terminating the JVM. */
internal fun replayMain(args: Array<String>): Int {
    val overwrite = args.size == POSITIONAL_ARGS + 1 && args[POSITIONAL_ARGS] == OVERWRITE_FLAG
    if (args.size != POSITIONAL_ARGS && !overwrite) {
        System.err.println(
            "usage: ExperimentalReplayMain <canonical-input> <output> <source-sha> <input-sha256> [$OVERWRITE_FLAG]",
        )
        return EXIT_USAGE
    }
    return try {
        val inputFile = File(args[0])
        val outputFile = File(args[1])
        require(inputFile.canonicalFile != outputFile.canonicalFile) { "input and output resolve to the same path" }
        require(overwrite || !outputFile.exists()) { "output exists; pass $OVERWRITE_FLAG to replace it" }
        val bytes = inputFile.readBytes()
        val rows = if (declaresLiveSmootherSchema(bytes)) {
            runLiveSmootherReplay(parseLiveSmootherReplay(bytes), args[2], args[3])
        } else {
            runReplay(parseReplay(bytes), args[2], args[3])
        }
        writeAtomically(outputFile, rows.joinToString("\n", postfix = "\n"))
        EXIT_OK
    } catch (error: IllegalArgumentException) {
        System.err.println("replay failed: ${error.message}")
        EXIT_FAILED
    } catch (error: IllegalStateException) {
        System.err.println("replay failed: ${error.message}")
        EXIT_FAILED
    } catch (error: IOException) {
        System.err.println("replay failed: ${error.message}")
        EXIT_FAILED
    }
}

internal fun writeAtomically(target: File, text: String) {
    val directory = target.absoluteFile.parentFile.toPath()
    val temporary = Files.createTempFile(directory, "${target.name}.", ".partial")
    try {
        Files.write(temporary, text.toByteArray(Charsets.UTF_8))
        Files.move(temporary, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
