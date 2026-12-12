@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import java.io.File
import kotlin.system.exitProcess

private const val EXIT_OK = 0
private const val EXIT_FAILED = 1
private const val EXIT_USAGE = 2

/**
 * Usage: `<canonical-input.jsonl> <output.jsonl> <implementation-source-sha> <original-input-sha256>`.
 *
 * The input must be the canonical snapshot written by `validate_replay_input.py`; the SHA-256 is that of the
 * original bytes so both implementations stamp the same identity. Nothing is written when any row fails.
 */
public fun main(args: Array<String>) {
    exitProcess(replayMain(args))
}

/** Returns the process exit code so tests can assert failure without terminating the JVM. */
internal fun replayMain(args: Array<String>): Int {
    if (args.size != 4) {
        System.err.println("usage: ExperimentalReplayMain <canonical-input> <output> <source-sha> <input-sha256>")
        return EXIT_USAGE
    }
    return try {
        val input = parseReplay(File(args[0]).readBytes())
        val rows = runReplay(input, args[2], args[3])
        File(args[1]).writeText(rows.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        EXIT_OK
    } catch (error: IllegalArgumentException) {
        System.err.println("replay failed: ${error.message}")
        EXIT_FAILED
    } catch (error: IllegalStateException) {
        System.err.println("replay failed: ${error.message}")
        EXIT_FAILED
    }
}
