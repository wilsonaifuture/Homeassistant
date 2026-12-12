plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI passes VERSION_CODE (run number + 100) so every build is newer than the last.
val appVersionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 3

android {
    namespace = "com.example.tabletguardfire"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.tabletguardfire"
        minSdk = 28 // Fire OS 7 (Fire HD 8, 10th gen) = Android 9
        targetSdk = 35
        versionCode = appVersionCode
        versionName = "1.2.$appVersionCode"
    }

    // One fixed key for every build, so a new APK installs over the old one and keeps settings.
    // The key is NOT in this public repo: CI writes it from the GitHub secrets
    // TABLETGUARD_KEYSTORE_B64 / TABLETGUARD_KEYSTORE_PASSWORD and sets these env vars.
    // Without them (e.g. a local Android Studio build) the normal debug key is used.
    val ksPath = System.getenv("TG_KEYSTORE_PATH")
    val ksPass = System.getenv("TG_KEYSTORE_PASSWORD")
    val useFixedKey = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() && file(ksPath).exists()
    signingConfigs {
        if (useFixedKey) {
            create("fixed") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                keyAlias = "tabletguard"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        debug { if (useFixedKey) signingConfig = signingConfigs.getByName("fixed") }
        release {
            isMinifyEnabled = false
            if (useFixedKey) signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    // On-device face detection (model bundled in the APK, works offline)
    implementation("com.google.mlkit:face-detection:16.1.7")
}
