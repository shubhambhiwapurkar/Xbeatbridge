plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.beatbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.beatbridge"
        minSdk = 29          // Android 10: first version that can capture other apps' audio
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        // A fixed, checked-in key so every build installs over the previous one.
        // This is a sideload key, not a Play Store key.
        create("sideload") {
            storeFile = file("sideload.keystore")
            storePassword = "beatbridge"
            keyAlias = "beatbridge"
            keyPassword = "beatbridge"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("sideload")
        }
        debug {
            signingConfig = signingConfigs.getByName("sideload")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}
