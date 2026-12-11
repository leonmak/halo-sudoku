import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "xyz.halo.sudoku"
    compileSdk = 34

    defaultConfig {
        applicationId = "xyz.halo.sudoku"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "0.1.2"
    }

    // Release key: a properties file (storeFile, storePassword, keyAlias, keyPassword) kept outside
    // the repo, at $HALO_SIGNING or ~/.android/halo-sudoku-release.properties. Without it, release
    // builds are signed with the debug key, which is fine for building it yourself.
    val signingProps = file(System.getenv("HALO_SIGNING")
        ?: "${System.getProperty("user.home")}/.android/halo-sudoku-release.properties")
    signingConfigs {
        if (signingProps.exists()) create("release") {
            val p = Properties().apply { signingProps.inputStream().use { load(it) } }
            storeFile = file(p.getProperty("storeFile"))
            storePassword = p.getProperty("storePassword")
            keyAlias = p.getProperty("keyAlias")
            keyPassword = p.getProperty("keyPassword")
        }
    }

    buildTypes {
        // Native ONNX Runtime and ML Kit code is ~30 MB per CPU type. Releases carry only 64-bit ARM
        // (phones, and emulators on Apple silicon); debug builds add x86_64 for emulators on Intel.
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            ndk { abiFilters += listOf("arm64-v8a") }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Keep the model file as-is in the APK (ONNX Runtime reads it from memory)
    androidResources { noCompress += "onnx" }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(project(":core"))
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // On-device text recognition (Latin script, model bundled in the app: works offline)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // Runs the PaddleOCR digit model (assets/ppocr) on the phone's CPU
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
