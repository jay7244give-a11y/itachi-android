plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.itachi.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.itachi.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 908
        versionName = "0.9.8-android"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ""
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
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
        }
        jniLibs {
            pickFirsts += listOf(
                "**/libc++_shared.so",
                "**/libjnidispatch.so",
                "**/libvosk.so",
                "**/libsherpa-onnx-jni.so",
                "**/libonnxruntime.so"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.apache.commons:commons-compress:1.21")

    // On-device llama.cpp GGUF inference runtime (MIT, arm64-v8a NEON, 16KB Android 15 ready).
    // Enabled in CI / online builds via -PenableLocalLlama=true; offline sandbox tests stay green without it.
    if (project.findProperty("enableLocalLlama")?.toString()?.toBoolean() == true) {
        implementation("dev.ffmpegkit-maintained:llama-android:0.1.1")
    }

    // On-device Vosk offline STT runtime (Apache-2.0, 16kHz PCM streaming + JNA AAR).
    // Enabled in CI / online builds via -PenableVosk=true; offline sandbox tests stay green without it.
    if (project.findProperty("enableVosk")?.toString()?.toBoolean() == true) {
        implementation("net.java.dev.jna:jna:5.13.0@aar")
        implementation("com.alphacephei:vosk-android:0.3.47") {
            exclude(group = "net.java.dev.jna", module = "jna")
        }
    }

    // On-device Sherpa-ONNX streaming ASR runtime (Apache-2.0, arm64-v8a prebuilt AAR in app/libs/).
    // Enabled in CI / online builds via -PenableSherpaOnnx=true; offline sandbox tests stay green without it.
    if (project.findProperty("enableSherpaOnnx")?.toString()?.toBoolean() == true) {
        val sherpaAar = file("libs/sherpa-onnx.aar")
        if (sherpaAar.exists()) {
            implementation(files(sherpaAar))
        } else {
            throw GradleException("enableSherpaOnnx=true requires app/libs/sherpa-onnx.aar (downloaded automatically in CI).")
        }
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}
