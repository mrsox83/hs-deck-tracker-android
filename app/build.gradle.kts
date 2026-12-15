import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.stroexd.hsdecktracker"
    compileSdk = 36
    testBuildType = "fusionTest"

    defaultConfig {
        applicationId = "com.stroexd.hsdecktracker"
        minSdk = 26
        targetSdk = 36
        // Release builds get both from the release workflow (see docs/RELEASING.md)
        versionCode = providers.gradleProperty("versionCode").orNull?.toInt() ?: 10500
        versionName = providers.gradleProperty("versionName").orNull ?: "1.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // ML Kit and ONNX Runtime ship native libraries; real devices are ARM only. The x86_64 emulator needs -Pabis=x86_64
            abiFilters += providers.gradleProperty("abis").orNull?.split(",") ?: listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Only the release workflow has the signing key; other release builds are signed with the debug key
    val releaseKeystore = providers.environmentVariable("SIGNING_KEYSTORE").orNull?.let(::file)?.takeIf { it.exists() }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storeType = "PKCS12"
                storePassword = providers.environmentVariable("SIGNING_PASSWORD").get()
                keyAlias = "release"
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        create("fusionTest") {
            initWith(getByName("debug"))
            // R4 uses a fresh identity because the accepted R3 debug signing key is no longer available.
            // Keeping R3 installed is safer than uninstalling it or pretending a differently signed APK can update it.
            applicationIdSuffix = ".fusiontestr4"
            resValue("string", "background_tracker_label", "HS Deck Tracker Fusion R4 Test – background tracking")
            versionNameSuffix = "-fusiontestr4"
            matchingFallbacks += listOf("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Compressed native libraries keep the download small (ONNX Runtime alone is tens of MB unpacked)
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    // R5 restricted post-match reader; pinned to the reviewed companion source API.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.onnxruntime.android)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
}
