package io.github.kmpfacelink

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

/**
 * Writes [FaceTrackingSnapshotFixtures] as `facelink-face-tracking-snapshot/1` JSONL, one snapshot per line.
 *
 * Usage: `<output.jsonl> [--overwrite]`. The committed reference is
 * `rust/crates/facelink-replay/tests/snapshot/face_tracking_snapshots.kotlin.jsonl`; `scripts/kotlin_rust_parity.py`
 * runs this through the `exportFaceTrackingSnapshots` Gradle task, has the Rust codec re-encode the result and
 * compares both. An existing output is replaced only with `--overwrite`, through a same-directory temporary file.
 */
internal object FaceTrackingSnapshotExport {

    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args))
    }

    /** Returns the process exit code: 0 written, 1 refused or failed, 2 usage error. */
    fun run(args: Array<String>): Int {
        val overwrite = args.size == 2 && args[1] == OVERWRITE_FLAG
        if (args.size != 1 && !overwrite) {
            System.err.println("usage: FaceTrackingSnapshotExport <output.jsonl> [$OVERWRITE_FLAG]")
            return EXIT_USAGE
        }
        val target = File(args[0])
        if (target.exists() && !overwrite) {
            System.err.println("$target exists; pass $OVERWRITE_FLAG to replace it")
            return EXIT_FAILED
        }
        return try {
            writeAtomically(target, render())
            EXIT_OK
        } catch (error: IOException) {
            System.err.println("snapshot export failed: ${error.message}")
            EXIT_FAILED
        }
    }

    /** Every fixture case encoded, one per line, with a trailing newline. */
    fun render(): String =
        FaceTrackingSnapshotFixtures.cases.joinToString("\n", postfix = "\n") { (_, data) ->
            FaceTrackingSnapshotJson.encode(data)
        }

    private fun writeAtomically(target: File, text: String) {
        val directory = target.absoluteFile.parentFile.toPath()
        val temporary = Files.createTempFile(directory, "${target.name}.", ".partial")
        try {
            Files.write(temporary, text.toByteArray(Charsets.UTF_8))
            Files.move(temporary, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private const val OVERWRITE_FLAG = "--overwrite"
    private const val EXIT_OK = 0
    private const val EXIT_FAILED = 1
    private const val EXIT_USAGE = 2
}
