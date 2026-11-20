plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.opendive.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.opendive.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 5
        versionName = "1.4.0"
        // The ONNX runtime ships native code for four CPU types at 15-20 MB each. Phones need
        // arm64 only; the debug build adds x86_64 so it also runs in the emulator.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        debug {
            ndk { abiFilters += "x86_64" }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    androidResources {
        // The CLIP text encoder is copied out of the APK on first use; storing it uncompressed
        // makes that a plain copy and lets the app read its exact size.
        noCompress += "onnx"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    // Runs the MobileCLIP text encoder (assets/clip/text_encoder.onnx) for typed search prompts.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")

    testImplementation("junit:junit:4.13.2")
}
