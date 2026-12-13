package io.github.kmpfacelink.research.temporal

import java.io.File
import kotlin.system.exitProcess

/**
 * Writes the synthetic causal smoothing benchmark report (#1004). Synthetic, not human qualification.
 *
 * Usage: `SmoothingBenchmarkMainKt <report.md> <source-revision> [--overwrite]`. Run through
 * `./gradlew :kmp-facelink:smoothingBenchmark`, which supplies both arguments. An existing report is
 * kept unless `--overwrite` is passed.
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
    output.writeText(SmoothingBenchmark.render(SmoothingBenchmark.run(), positional[1]))
    println("Wrote ${SmoothingBenchmark.LABEL} smoothing benchmark report to $output")
}

private const val OVERWRITE_FLAG = "--overwrite"
