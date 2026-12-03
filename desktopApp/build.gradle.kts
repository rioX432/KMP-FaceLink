plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":kmp-facelink"))
    implementation(libs.kotlinx.coroutines.core)
}

application {
    mainClass.set("io.github.kmpfacelink.sample.desktop.FaceLinkDesktopKt")
}
