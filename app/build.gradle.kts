import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "com.basira.phone"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.basira.phone"
        minSdk = 29
        targetSdk = 36
        versionCode = 219
        versionName = "2.11.32"
        ndk { abiFilters += listOf("arm64-v8a") }
        // Meta Wearables DAT in Developer Mode: app attestation is not used, so both values are
        // the literal 0. They are placeholders because the SDK reads them from the merged manifest.
        manifestPlaceholders["mwdat_application_id"] = "0"
        manifestPlaceholders["mwdat_client_token"] = "0"
    }

    signingConfigs {
        create("release") {
            if (keystoreProperties.isNotEmpty()) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            applicationIdSuffix = ".offline"
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    lint { checkReleaseBuilds = false; abortOnError = false }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs {
            useLegacyPackaging = true
            // tasks-core and litert both carry the same C++ runtime; one copy is enough.
            pickFirsts += "**/libc++_shared.so"
        }
    }

    androidResources {
        // A compressed .tflite cannot be memory-mapped on the phone; MediaPipe needs it raw.
        noCompress += "tflite"
        // Tesseract opens its model from the app's files directory, never from inside the APK; it
        // is stored uncompressed so the copy is the bytes it expects and not a zip stream.
        noCompress += "traineddata"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation("androidx.camera:camera-view:1.7.0")

    implementation(libs.okhttp.core)
    implementation(libs.kotlinx.coroutines.android)

    // Ray-Ban Meta glasses as a second camera: the DAT SDK talks to the Meta AI app over BLE and
    // hands back frames. Same description path, same on-device model; only the source changes.
    implementation("com.meta.wearable:mwdat-core:1.2.0")
    implementation("com.meta.wearable:mwdat-camera:1.2.0")
    // The glasses transcribe speech themselves and hand back text, so a voice command needs no
    // speech model on the phone and no microphone capture of our own.
    implementation("com.meta.wearable:mwdat-speech:1.2.0")
    // The glasses' own capture button and touch surface, so his hand on the glasses is a command.
    implementation("com.meta.wearable:mwdat-inputs:1.2.0")

    testImplementation("junit:junit:4.13.2")

    // Phase 2: the on-device model, in 1.1.70's exact shape, behind a switch that is off.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // Gemini Nano, if the phone has it: the question is asked first, nothing depends on it.
    implementation("com.google.mlkit:genai-image-description:1.0.0-beta2")
    // Primary translator: ML Kit on the phone. Marian stays behind the same door as the fallback.
    implementation("com.google.mlkit:translate:17.0.3")

    // Reading text: Tesseract with the Arabic model inside the app. ML Kit has no Arabic model at
    // all - its text recognisers are Latin, Chinese, Devanagari, Japanese and Korean - so the
    // offline Arabic reader is Tesseract, and the model travels in the APK so the first offline
    // screen already reads.
    implementation("com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.8.0")

    // Recognition: face detection and embedding on the phone, nothing leaves the device. Both
    // models run on the LiteRT interpreter that already ships with the scene model, so the app
    // carries one native runtime instead of two. MediaPipe's tasks library was removed in 2.7.3:
    // it aborted the process on the enrol screen, and it cannot be tested without a phone.

}

// litert and litert-ynnpack are one artifact under two names: byte-identical classes.jar, and both
// declare the manifest package com.google.ai.edge.litert.impl, which makes the manifest merger stop.
// litert-ynnpack is the copy that has shipped on his phone since 2.6.6 (same libLiteRt.so, sha
// 266fee9e…), so that is the one we keep and `litert` is the one we drop. Interpreter comes from
// litert-ynnpack's classes.jar, which is the same jar.
configurations.configureEach {
    exclude(group = "com.google.ai.edge.litert", module = "litert")
}

// The download tests print their trace lines; without this Gradle swallows them.
tasks.withType<Test>().configureEach {
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
    }
}
