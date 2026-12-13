package io.github.kmpfacelink.research.personalization

import java.io.File
import kotlin.system.exitProcess

/**
 * Writes the synthetic personal-profile matched replay report (#1042). Synthetic, not human qualification.
 *
 * Usage: `PersonalReplayMainKt <report.md> <source-revision> [--overwrite]`. Run through
 * `./gradlew :kmp-facelink:personalProfileReplay`, which supplies both arguments. An existing report is kept unless
 * `--overwrite` is passed.
 */
fun main(args: Array<String>) {
    val overwrite = args.contains(OVERWRITE_FLAG)
    val positional = args.filter { it != OVERWRITE_FLAG }
    if (positional.size != 2) {
        System.err.println("usage: <report.md> <source-revision> [$OVERWRITE_FLAG]")
        exitProcess(2)
    }
    val output = File(positional[0])
    if (output.exists() && !overwrite) {
        System.err.println("$output exists; pass $OVERWRITE_FLAG to replace it")
        exitProcess(1)
    }
    output.absoluteFile.parentFile?.mkdirs()
    output.writeText(PersonalReplayReport.render(PersonalReplayComparison.run(), positional[1]))
    println("Wrote ${PersonalReplayComparison.LABEL} personal-profile replay report to $output")
}

private const val OVERWRITE_FLAG = "--overwrite"
