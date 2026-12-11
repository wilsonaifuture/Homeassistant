plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.tabletguardfire"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.tabletguardfire"
        minSdk = 28 // Fire OS 7 (Fire HD 8, 10th gen) = Android 9
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release { isMinifyEnabled = false }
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
