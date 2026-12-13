import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.skie)
    alias(libs.plugins.dokka)
}

dokka {
    moduleName.set("KMP-FaceLink")
}

kotlin {
    explicitApi()
    compilerOptions {
        // expect/actual classes are an intentional public KMP boundary in this module.
        freeCompilerArgs.add("-Xexpect-actual-classes")
        // Keep compatibility accessors available, but prevent new source warnings in CI.
        allWarningsAsErrors.set(true)
    }

    jvm {
        compilerOptions {
            // Keep the public JVM artifact readable by the ABI validator even when Gradle runs on a newer JDK.
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        compilerOptions {
            // This target's MediaPipe bridge is implemented through Kotlin/Wasm JS interop.
            optIn.add("kotlin.js.ExperimentalWasmJsInterop")
        }
        browser()
    }

    android {
        namespace = "io.github.kmpfacelink"
        compileSdk = 35
        minSdk = 24
        optimization {
            consumerKeepRules.apply {
                publish = true
                file("consumer-proguard-rules.pro")
            }
        }
        withHostTestBuilder {}.configure {
            // android.util.Log is called from HolisticTrackerConfig's init path
            // (FaceLinkLogger); host-JVM unit tests need no-op stubs for it.
            isReturnDefaultValues = true
        }
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }

    val xcf = XCFramework("KMPFaceLink")
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { target ->
        target.binaries.framework {
            baseName = "KMPFaceLink"
            isStatic = true
            xcf.add(this)
        }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        val nonMobileMain by creating {
            dependsOn(commonMain.get())
        }

        jvmMain {
            dependsOn(nonMobileMain)
        }

        val wasmJsMain by getting {
            dependsOn(nonMobileMain)
        }

        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }

        androidMain.dependencies {
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.mediapipe.tasks.vision)
            implementation(libs.litert)
            implementation(libs.camerax.core)
            implementation(libs.camerax.camera2)
            implementation(libs.camerax.lifecycle)
            implementation(libs.androidx.core)
            implementation(libs.androidx.lifecycle.runtime)
        }

        jvmMain.dependencies {
            implementation(libs.onnxruntime)
            implementation(libs.javacv)
            implementation(libs.openblas)
            implementation(libs.opencv)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        jvmTest.dependencies {
            // Parses the shared cbridge conformance fixture (JsonElement API only, no serialization plugin needed).
            implementation(libs.kotlinx.serialization.json)
        }

        getByName("androidHostTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.junit)
            implementation(libs.robolectric)
        }

        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.test.runner)
            implementation(libs.androidx.test.junit)
            implementation(libs.androidx.test.core)
        }
    }
}

// Expose the shared cross-repo conformance fixture (kmp-facelink-cbridge/conformance/) to
// LiveLinkConformanceFixtureTest so the golden file and LiveLinkBlendShapes cannot drift.
// The fixture is declared as a task input so editing it re-runs the test (no stale cache hit).
val standardJvmTest = tasks.named<Test>("jvmTest") {
    val conformanceFixture = rootProject.layout.projectDirectory
        .file("kmp-facelink-cbridge/conformance/live_link_conformance.json")
    inputs.file(conformanceFixture)
        .withPropertyName("liveLinkConformanceFixture")
        .withPathSensitivity(PathSensitivity.NONE)
    systemProperty("kmpfacelink.conformance.fixture", conformanceFixture.asFile.absolutePath)
    // Private biometric replay is a separately authorized local quality lane. It must not appear
    // as a green test case in the source-only PR gate.
    filter.excludeTestsMatching("*CheekPuffContourFrozenRuleTest*")
}

tasks.register<Test>("privateCheekPuffQualityCheck") {
    group = "verification"
    description = "Replay the frozen cheek-puff rule against locally authorized private inputs"
    dependsOn("jvmTestClasses")
    testClassesDirs = standardJvmTest.get().testClassesDirs
    classpath = standardJvmTest.get().classpath
    filter.includeTestsMatching("*CheekPuffContourFrozenRuleTest*")
    shouldRunAfter(standardJvmTest)
}

// Relative paths resolve against the repository root.
// Usage: ./gradlew :kmp-facelink:experimentalReplay -PreplayInput=<input.jsonl> [-PreplayOutput=<out.jsonl>]
//        [-PreplaySourceSha=<40 hex>]
// The input is validated strictly by Python first; Kotlin only ever reads the canonical snapshot, and the
// original-bytes SHA-256 from the validator's receipt is stamped into the output header.
val replayDir = layout.buildDirectory.dir("experimental-replay")
val replayInput = providers.gradleProperty("replayInput")
val replayOverwrite = providers.gradleProperty("replayOverwrite").map { it == "true" }.orElse(false)

val validateReplayInput = tasks.register<Exec>("validateReplayInput") {
    group = "verification"
    description = "Strictly validate a replay input and write its canonical snapshot and hash receipt"
    val canonical = replayDir.map { it.file("canonical.jsonl") }
    val receipt = replayDir.map { it.file("receipt.json") }
    val output = providers.gradleProperty("replayOutput")
        .orElse(replayDir.map { it.file("output.jsonl").asFile.path })
    val overwrite = replayOverwrite
    doFirst {
        val inputFile = rootProject.file(replayInput.orNull ?: throw GradleException("Pass -PreplayInput=<input.jsonl>"))
        val outputFile = file(output.get())
        val intermediates = listOf(canonical.get().asFile, receipt.get().asFile)
        // Refuse before deleting anything: the input, a previous report and the intermediates must stay intact.
        if (inputFile.canonicalFile == outputFile.canonicalFile ||
            intermediates.any { it.canonicalFile == outputFile.canonicalFile || it.canonicalFile == inputFile.canonicalFile }
        ) {
            throw GradleException("replayOutput must not resolve to the input or to a replay intermediate: $outputFile")
        }
        if (outputFile.exists() && !overwrite.get()) {
            throw GradleException("$outputFile exists; pass -PreplayOverwrite=true to replace it")
        }
        // Only intermediates are cleared, so an invalid input can never leave a stale canonical snapshot behind.
        intermediates.forEach { it.delete() }
        replayDir.get().asFile.mkdirs()
    }
    val validator = rootProject.layout.projectDirectory.file("tools/facelink_conformance/validate_replay_input.py")
    // Resolved at execution time so configuring the task (tasks --all, IDE sync) works without -PreplayInput.
    argumentProviders.add(
        CommandLineArgumentProvider {
            val input = replayInput.orNull ?: throw GradleException("Pass -PreplayInput=<input.jsonl>")
            listOf(
                validator.asFile.path,
                rootProject.file(input).path,
                "--canonical-out", canonical.get().asFile.path,
                "--receipt-out", receipt.get().asFile.path,
            )
        },
    )
    executable = "python3"
}

tasks.register<JavaExec>("experimentalReplay") {
    group = "verification"
    description = "Replay a validated canonical replay input through the experimental processor"
    dependsOn(validateReplayInput, "jvmTestClasses")
    classpath = standardJvmTest.get().classpath + files(standardJvmTest.get().testClassesDirs)
    mainClass.set("io.github.kmpfacelink.ExperimentalReplayMainKt")
    val canonical = replayDir.map { it.file("canonical.jsonl").asFile }
    val receipt = replayDir.map { it.file("receipt.json").asFile }
    val output = providers.gradleProperty("replayOutput")
        .orElse(replayDir.map { it.file("output.jsonl").asFile.path })
    val sourceSha = providers.gradleProperty("replaySourceSha").orElse(
        providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText.map { it.trim() },
    )
    argumentProviders.add(
        CommandLineArgumentProvider {
            @Suppress("UNCHECKED_CAST")
            val parsed = groovy.json.JsonSlurper().parse(receipt.get()) as Map<String, Any?>
            listOf(
                canonical.get().path,
                output.get(),
                sourceSha.get(),
                parsed.getValue("original_input_sha256") as String,
            ) + if (replayOverwrite.get()) listOf("--overwrite") else emptyList()
        },
    )
}

// Writes the synthetic FaceTrackingData fixtures as facelink-face-tracking-snapshot/1 JSONL; relative paths resolve
// against the repository root. scripts/kotlin_rust_parity.py runs it and has the Rust codec re-encode the result.
// Usage: ./gradlew :kmp-facelink:exportFaceTrackingSnapshots -PsnapshotOutput=<out.jsonl> [-PsnapshotOverwrite=true]
tasks.register<JavaExec>("exportFaceTrackingSnapshots") {
    group = "verification"
    description = "Write the synthetic FaceTrackingData snapshot fixtures for the Kotlin/Rust codec comparison"
    dependsOn("jvmTestClasses")
    classpath = standardJvmTest.get().classpath + files(standardJvmTest.get().testClassesDirs)
    mainClass.set("io.github.kmpfacelink.FaceTrackingSnapshotExport")
    val output = providers.gradleProperty("snapshotOutput")
    val overwrite = providers.gradleProperty("snapshotOverwrite").map { it == "true" }.orElse(false)
    argumentProviders.add(
        CommandLineArgumentProvider {
            val path = output.orNull ?: throw GradleException("Pass -PsnapshotOutput=<out.jsonl>")
            listOf(rootProject.file(path).path) + if (overwrite.get()) listOf("--overwrite") else emptyList()
        },
    )
}

// Same-input replay (#1034): runs the FaceLink decoded-RGB arms (raw, an independent rerun, the default live EMA
// smoother, and the LIVE_STREAM lane reported UNAVAILABLE) over one clip and writes facelink-arm-stream/1 files.
// scripts/same_input_replay.py validates the manifest, renders the frames and runs this task; relative paths resolve
// against the repository root.
// Usage: ./gradlew :kmp-facelink:sameInputReplay -PsameInputManifest=<manifest.json> -PsameInputFrames=<frames.rgba>
//        -PsameInputOut=<dir> [-PsameInputSourceSha=<40 hex>] [-PsameInputOverwrite=true]
tasks.register<JavaExec>("sameInputReplay") {
    group = "verification"
    description = "Run the FaceLink same-input replay arms over a validated decoded-RGB clip"
    dependsOn("jvmTestClasses")
    classpath = standardJvmTest.get().classpath + files(standardJvmTest.get().testClassesDirs)
    mainClass.set("io.github.kmpfacelink.SameInputReplayMainKt")
    val manifest = providers.gradleProperty("sameInputManifest")
    val frames = providers.gradleProperty("sameInputFrames")
    val out = providers.gradleProperty("sameInputOut")
    val overwrite = providers.gradleProperty("sameInputOverwrite").map { it == "true" }.orElse(false)
    val sourceSha = providers.gradleProperty("sameInputSourceSha").orElse(
        providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText.map { it.trim() },
    )
    argumentProviders.add(
        CommandLineArgumentProvider {
            val paths = listOf(manifest to "sameInputManifest", frames to "sameInputFrames", out to "sameInputOut")
                .map { (value, name) -> rootProject.file(value.orNull ?: throw GradleException("Pass -P$name=<path>")).path }
            paths + sourceSha.get() + if (overwrite.get()) listOf("--overwrite") else emptyList()
        },
    )
}

// Synthetic causal smoothing benchmark (#1004): synthetic, not human qualification.
// Usage: ./gradlew :kmp-facelink:smoothingBenchmark [-PsmoothingBenchmarkOutput=<report.md>]
//        [-PsmoothingBenchmarkOverwrite=true] [-PsmoothingBenchmarkSourceSha=<40 hex>]
// Relative output paths resolve against the repository root; an existing report is kept unless overwritten.
tasks.register<JavaExec>("smoothingBenchmark") {
    group = "verification"
    description = "Write the synthetic causal smoothing benchmark report (synthetic, not human qualification)"
    dependsOn("jvmTestClasses")
    classpath = standardJvmTest.get().classpath + files(standardJvmTest.get().testClassesDirs)
    mainClass.set("io.github.kmpfacelink.research.temporal.SmoothingBenchmarkMainKt")
    val output = providers.gradleProperty("smoothingBenchmarkOutput").map { rootProject.file(it).path }
        .orElse(layout.buildDirectory.file("smoothing-benchmark/report.md").map { it.asFile.path })
    val overwrite = providers.gradleProperty("smoothingBenchmarkOverwrite").map { it == "true" }.orElse(false)
    val sourceSha = providers.gradleProperty("smoothingBenchmarkSourceSha").orElse(
        providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText.map { it.trim() },
    )
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(output.get(), sourceSha.get()) + if (overwrite.get()) listOf("--overwrite") else emptyList()
        },
    )
}
