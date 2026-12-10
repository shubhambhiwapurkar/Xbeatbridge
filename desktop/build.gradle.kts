// BeatBridge for Windows (and macOS/Linux): Compose Desktop app on the shared :core engine.
// Build an installer on Windows with:  gradlew :desktop:packageMsi   (or packageExe)
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jmdns:jmdns:3.5.12")          // finds WLEDs, advertises the remote
    implementation("org.slf4j:slf4j-nop:2.0.16")      // silence jmdns logging
    implementation("com.google.zxing:core:3.5.3")     // QR code for the phone remote
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")
}

compose.desktop {
    application {
        mainClass = "app.beatbridge.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Dmg)
            packageName = "BeatBridge"
            packageVersion = System.getenv("VERSION") ?: "3.0.0"   // CI sets 3.0.<run> so installers upgrade in place
            description = "Music-reactive light shows for WLED"
            vendor = "BeatBridge"
            // jdk.httpserver: the phone remote; java.naming/logging: mDNS discovery
            modules("jdk.httpserver", "java.naming", "java.logging", "jdk.unsupported", "java.net.http")
            windows {
                menuGroup = "BeatBridge"
                shortcut = true
                menu = true
                perUserInstall = true            // no admin rights needed
                dirChooser = false
                upgradeUuid = "5b2f8d1e-7c43-4a7e-9d5a-1f0e6b3c2a91"
                iconFile.set(project.file("src/main/resources/icon.ico"))
            }
            linux { iconFile.set(project.file("src/main/resources/icon.png")) }
        }
    }
}
