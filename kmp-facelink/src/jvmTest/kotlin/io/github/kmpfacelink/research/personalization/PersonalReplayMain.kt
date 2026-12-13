package io.github.kmpfacelink.research.personalization

import java.io.File
import kotlin.system.exitProcess

/**
 * Writes the synthetic personal-profile matched replay report (#1042). Synthetic, not human qualification.
 *
 * Usage: `PersonalReplayMainKt <report.md> <source-revision> [--overwrite] [--seed=<int>]`. Run through
 * `./gradlew :kmp-facelink:personalProfileReplay`, which supplies both arguments. An existing report is kept unless
 * `--overwrite` is passed. The seed defaults to the original, exploratory [PersonalReplayScenario.SEED].
 */
fun main(args: Array<String>) {
    val overwrite = args.contains(OVERWRITE_FLAG)
    val seedArgs = args.filter { it.startsWith(SEED_PREFIX) }
    val seed = seedArgs.singleOrNull()?.removePrefix(SEED_PREFIX)?.toIntOrNull()
    val positional = args.filter { it != OVERWRITE_FLAG && !it.startsWith(SEED_PREFIX) }
    val seedValid = seedArgs.isEmpty() || seed != null
    if (positional.size != 2 || !seedValid) {
        System.err.println("usage: <report.md> <source-revision> [$OVERWRITE_FLAG] [$SEED_PREFIX<int>]")
        exitProcess(2)
    }
    val output = File(positional[0])
    if (output.exists() && !overwrite) {
        System.err.println("$output exists; pass $OVERWRITE_FLAG to replace it")
        exitProcess(1)
    }
    output.absoluteFile.parentFile?.mkdirs()
    val report = PersonalReplayComparison.run(seed ?: PersonalReplayScenario.SEED)
    output.writeText(PersonalReplayReport.render(report, positional[1]))
    println("Wrote ${PersonalReplayComparison.LABEL} personal-profile replay report to $output")
}

private const val OVERWRITE_FLAG = "--overwrite"
private const val SEED_PREFIX = "--seed="
