plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Fester Signaturschlüssel: Android installiert Updates nur, wenn sie mit demselben Schlüssel signiert
// sind. Der Schlüssel liegt als GitHub-Secret vor (nie im öffentlichen Repository) und wird vom Workflow
// nach LICHT_KEYSTORE_FILE geschrieben. Fehlt er, wird – wie bisher – mit dem Debug-Schlüssel signiert.
val releaseKeystore = System.getenv("LICHT_KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.isFile }

// Versionsnummer: auf GitHub Actions die fortlaufende Build-Nummer (steigt mit jedem Build, damit Android
// Updates akzeptiert) plus Kurzform des Commits; lokal 1.0.0.
val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
val ciCommit = System.getenv("GITHUB_SHA")?.take(7)

android {
    namespace = "de.lichtlokal"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.lichtlokal"
        minSdk = 26
        targetSdk = 35
        versionCode = ciRunNumber ?: 1
        versionName = "1.0.${ciRunNumber ?: 0}" + (ciCommit?.let { " ($it)" } ?: "")
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("LICHT_KEYSTORE_PASSWORD")
                keyAlias = "licht"
                keyPassword = System.getenv("LICHT_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":tuya"))

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
