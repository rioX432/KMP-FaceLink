import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        compilerOptions {
            optIn.add("kotlin.js.ExperimentalWasmJsInterop")
        }
        browser()
        binaries.executable()
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":kmp-facelink"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}

tasks.register<Sync>("stageBrowserSample") {
    group = "distribution"
    description = "Stage the browser sample's static files and Kotlin/Wasm executable"
    dependsOn("wasmJsProcessResources", "wasmJsDevelopmentExecutableCompileSync")
    from(layout.buildDirectory.dir("processedResources/wasmJs/main"))
    from(layout.buildDirectory.dir("compileSync/wasmJs/main/developmentExecutable/kotlin")) {
        include("*.mjs", "*.wasm", "*.wasm.map", "custom-formatters.js")
    }
    into(layout.buildDirectory.dir("browser"))
}
