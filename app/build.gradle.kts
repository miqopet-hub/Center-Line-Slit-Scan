plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.centerline.slitscan"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.centerline.slitscan"
        // Android 10+: MediaStore writes to Pictures/ need no storage permission.
        // The Unihertz Titan 2 Elite ships with Android 14.
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Only for the emulator test that runs in CI; the app itself has no dependencies.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

// Intentionally no third-party dependencies in the app: framework Activity/widgets,
// MediaExtractor/MediaCodec, java.util.zip. Nothing to download at runtime.
