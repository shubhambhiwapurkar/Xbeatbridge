// Shared show engine (only dependency: BouncyCastle DTLS for Hue): audio analysis, effects, Auto Show, WLED protocols.
// Used by the Android app (:app) and the desktop app (:desktop).
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    // DTLS 1.2 (PSK) for Philips Hue Entertainment streaming; lightweight API only, no JSSE provider.
    implementation("org.bouncycastle:bctls-jdk18on:1.78.1")
    testImplementation("junit:junit:4.13.2")
}
