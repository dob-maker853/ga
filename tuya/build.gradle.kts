// Reine Kotlin-Bibliothek (ohne Android): lokales Tuya-Protokoll 3.3 / 3.4 / 3.5.
// Wird von der App ":licht" genutzt und lässt sich auf jedem PC mit Java testen.
plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // "api": JsonElement/JsonObject sind Teil der öffentlichen Schnittstelle
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
