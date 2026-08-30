import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val requiredWakeWordAssetChecksums = mapOf(
    "encoder.int8.onnx" to "408bbd740838c42d5bf6d1c5b80b3c88b616c7860b92d980328b5b068c76ae48",
    "decoder.onnx" to "63a22dd60f40fff082ac3e09afa507f6787da36df76ded2fbe145fa233e22c21",
    "joiner.int8.onnx" to "190d4067b4cc20b72a42a1916e69d92052000fb7051a427ebb1bc72a69207dc1",
    "tokens.txt" to "2d3f32311f9b692b964da3c90e830258d3e78e013cb0c992dbfb15cd5a1a71b0",
    "keywords.txt" to "80b14b4474f1d9f181e290b1b59dfc072e95222961118e7e8acbbd6bde75f8b3",
)
val requiredWakeWordAssets = requiredWakeWordAssetChecksums.keys
val sherpaRuntimeAar = "sherpa-onnx-1.13.6.aar"
val sherpaRuntimeAarChecksum = "0012d9a28f15bd6fb966b62b70a75da3990512fdccce28b83098248ce4be1698"

tasks.register("verifyWakeWordAssets") {
    val assetFiles = requiredWakeWordAssets.map { name ->
        layout.projectDirectory.file("src/main/assets/kws-zh-en/$name")
    }
    val runtimeFile = layout.projectDirectory.file("libs/$sherpaRuntimeAar")
    inputs.files(assetFiles)
    inputs.file(runtimeFile)
    requiredWakeWordAssetChecksums.forEach { (name, checksum) ->
        inputs.property("checksum.asset.$name", checksum)
    }
    inputs.property("checksum.runtime.$sherpaRuntimeAar", sherpaRuntimeAarChecksum)

    doLast {
        fun sha256(file: java.io.File, normalizeTextLineEndings: Boolean = false): String = MessageDigest
            .getInstance("SHA-256")
            .digest(
                if (normalizeTextLineEndings) {
                    file.readText(Charsets.UTF_8).replace("\r\n", "\n").toByteArray(Charsets.UTF_8)
                } else {
                    file.readBytes()
                }
            )
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        val filesByName = inputs.files.files.associateBy { it.name }
        val expectedAssets = inputs.properties
            .filterKeys { it.startsWith("checksum.asset.") }
            .mapKeys { it.key.removePrefix("checksum.asset.") }
            .mapValues { it.value.toString() }
        val missing = expectedAssets.keys.filterNot { filesByName[it]?.isFile == true }
        check(missing.isEmpty()) { "Missing wake-word assets: ${missing.joinToString()}" }
        val runtimeEntry = inputs.properties.entries.single { it.key.startsWith("checksum.runtime.") }
        val runtimeName = runtimeEntry.key.removePrefix("checksum.runtime.")
        val runtime = checkNotNull(filesByName[runtimeName]) { "Missing sherpa runtime: $runtimeName" }
        check(runtime.isFile) { "Missing sherpa runtime: $runtimeName" }
        val checksumMismatches = buildList {
            expectedAssets.forEach { (name, expected) ->
                val file = filesByName.getValue(name)
                if (sha256(file, normalizeTextLineEndings = name.endsWith(".txt")) != expected) add(name)
            }
            if (sha256(runtime) != runtimeEntry.value.toString()) add("libs/$runtimeName")
        }
        check(checksumMismatches.isEmpty()) {
            "Wake-word asset checksum mismatch: ${checksumMismatches.joinToString()}"
        }
        val keywords = filesByName.getValue("keywords.txt").readLines().filter { it.isNotBlank() }
        check(keywords.map { it.substringAfter('@') }.toSet() == setOf("XIAO_LE")) {
            "keywords.txt must contain exactly XIAO_LE"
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
        jniLibs {
            excludes += setOf(
                "lib/x86/**",
                "lib/x86_64/**",
            )
        }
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
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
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
    implementation(libs.zxing.android.embedded)

    // Image Loading
    implementation(libs.coil.compose)

    // Collections
    implementation(libs.kotlinx.collections.immutable)

    // Offline sherpa-onnx wake word runtime
    implementation(files("libs/sherpa-onnx-1.13.6.aar"))

    // RTMP Streaming (RootEncoder old version without Compose dependencies)
    implementation(libs.rtmp.client)
}
