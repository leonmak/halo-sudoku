plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Image processing and the solver: plain Kotlin, no Android, so tests run on any JVM
// (and can draw test photos with java.awt).
kotlin { jvmToolchain(17) }

dependencies {
    // The app supplies onnxruntime-android (same ai.onnxruntime API); tests use the desktop build.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
}

tasks.test { systemProperty("java.awt.headless", "true") }
