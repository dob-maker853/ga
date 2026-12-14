import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "de.gespraechsanteil"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.gespraechsanteil"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
        // Nur 64-Bit-ARM (praktisch alle aktuellen Handys) + x86_64 (Emulator) – hält die APK klein
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Für einfache Installation wird auch der Release-Build mit dem Debug-Schlüssel signiert.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    // ONNX-Modelle unkomprimiert ablegen (schnelleres Laden)
    androidResources { noCompress += "onnx" }
}

// ---------------------------------------------------------------------------
// sherpa-onnx (Apache-2.0, https://github.com/k2-fsa/sherpa-onnx) und die
// Modelle werden beim ersten Build automatisch von GitHub geladen.
// ---------------------------------------------------------------------------
val sherpaVersion = "2.0.4"
val downloads = mapOf(
    "libs/sherpa-onnx-$sherpaVersion.aar" to
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar",
    // Silero VAD – Sprachaktivitätserkennung
    "src/main/assets/silero_vad.onnx" to
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
    // CAM++ Sprecher-Embedding-Modell (3D-Speaker), trainiert auf VoxCeleb
    "src/main/assets/speaker_embedding.onnx" to
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
)

// Bereits beim Gradle-Sync laden, damit Android Studio die Bibliothek sofort kennt.
downloads.forEach { (path, url) ->
    val target = project.file(path)
    if (target.exists() && target.length() > 0) return@forEach
    target.parentFile.mkdirs()
    logger.lifecycle("Lade $url")
    val tmp = File(target.path + ".part")
    URI(url).toURL().openStream().use { input ->
        tmp.outputStream().use { output -> input.copyTo(output) }
    }
    check(tmp.renameTo(target)) { "Konnte $target nicht anlegen" }
}

dependencies {
    implementation(files("libs/sherpa-onnx-$sherpaVersion.aar"))

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    testImplementation("junit:junit:4.13.2")
}
