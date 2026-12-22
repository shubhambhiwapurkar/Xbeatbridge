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
        versionCode = 7
        versionName = "3.3"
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    packaging {
        jniLibs {
            // Compressed in the APK (smaller download; Android unpacks it once on install).
            useLegacyPackaging = true
            // The backup AI's engine is 20-30 MB per CPU type; every phone that can run the model
            // is 64-bit ARM, so ship only that copy.
            excludes += listOf(
                "lib/armeabi-v7a/libllm_inference_engine_jni.so",
                "lib/x86/libllm_inference_engine_jni.so",
                "lib/x86_64/libllm_inference_engine_jni.so",
            )
        }
        // BouncyCastle (Hue streaming) ships the same OSGi/version manifests in each of its jars.
        resources {
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/versions/*/OSGI-INF/**",
                // Post-quantum tables and X.509 messages: not used by DTLS-PSK.
                "org/bouncycastle/pqc/**", "org/bouncycastle/x509/*.properties",
            )
        }
    }
}

dependencies {
    implementation(project(":core"))
    // AI DJ: Gemini Nano through ML Kit's Prompt API (on-device; only works on phones with AICore).
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    // Backup AI for phones without Gemini Nano: a small open model run with MediaPipe LLM Inference.
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
