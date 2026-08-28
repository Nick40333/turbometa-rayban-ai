plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val requiredWakeWordAssets = listOf(
    "encoder.int8.onnx",
    "decoder.onnx",
    "joiner.int8.onnx",
    "tokens.txt",
    "keywords.txt",
)

tasks.register("verifyWakeWordAssets") {
    doLast {
        val dir = file("src/main/assets/kws-zh-en")
        val missing = requiredWakeWordAssets.filterNot { dir.resolve(it).isFile }
        check(missing.isEmpty()) { "Missing wake-word assets: ${missing.joinToString()}" }
        val keywords = dir.resolve("keywords.txt").readLines().filter { it.isNotBlank() }
        check(keywords.map { it.substringAfter('@') }.toSet() == setOf("LAKE", "XIAO_LE", "ALAYA")) {
            "keywords.txt must contain exactly LAKE, XIAO_LE, and ALAYA"
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyWakeWordAssets") }

android {
    namespace = "com.smartview.glassai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smartview.glassai"
        minSdk = 31
        targetSdk = 34
        versionCode = 4
        versionName = "1.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            // Use debug keystore for now
            storeFile = file(System.getProperty("user.home") + "/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Split APKs by ABI for smaller file sizes
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true  // Also generate a universal APK
        }
    }
}

dependencies {
    testImplementation(libs.junit)
    // Meta Wearables DAT SDK
    implementation(libs.mwdat.core)
    implementation(libs.mwdat.camera)
    // implementation(libs.mwdat.mockdevice) // Only needed for testing

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.exifinterface)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Lifecycle
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Security
    implementation(libs.androidx.security.crypto)

    // Networking
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.gson)

    // Image Loading
    implementation(libs.coil.compose)

    // Collections
    implementation(libs.kotlinx.collections.immutable)

    // Picovoice Wake Word Detection
    implementation(libs.picovoice.porcupine)

    // Offline sherpa-onnx wake word runtime
    implementation(files("libs/sherpa-onnx-1.13.6.aar"))

    // RTMP Streaming (RootEncoder old version without Compose dependencies)
    implementation(libs.rtmp.client)
}
