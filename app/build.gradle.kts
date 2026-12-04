plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jingjeryen.booxnoter"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jingjeryen.booxnoter"
        minSdk = 30
        targetSdk = 34
        // CI passes -PbuildNumber=<run number>; local builds are 1.
        val buildNumber = (project.findProperty("buildNumber") as String?)?.toInt() ?: 1
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
        // The Go 10.3 (and every current BOOX) is 64-bit ARM; other ABIs only add Onyx native-library weight.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    packaging {
        // Several Onyx libraries ship their own libc++_shared.so.
        jniLibs { pickFirsts += listOf("**/libc++_shared.so") }
    }

    signingConfigs {
        create("release") {
            // Provided by CI from GitHub Secrets; absent locally (falls back to debug signing).
            val store = System.getenv("SIGNING_STORE_FILE")
            if (store != null) {
                storeFile = file(store)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (System.getenv("SIGNING_STORE_FILE") != null)
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    buildFeatures { buildConfig = true }
    lint { abortOnError = false }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric downloads its Android runtime at test time; use the same mirror.
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
        }
    }
}

dependencies {
    implementation(project(":core"))

    // Onyx pen SDK: low-latency raw drawing on BOOX. Versions and excludes follow Notable,
    // which runs them on current BOOX firmware.
    implementation("com.onyx.android.sdk:onyxsdk-pen:1.5.9") {
        exclude(group = "com.android.support")
        exclude(group = "com.onyx.android.sdk", module = "onyxsdk-geometry")
        exclude(group = "com.tencent", module = "mmkv")
    }
    implementation("com.onyx.android.sdk:onyxsdk-device:1.3.7") {
        exclude(group = "com.android.support")
    }
    implementation("com.onyx.android.sdk:onyxsdk-base:1.8.10") {
        exclude(group = "com.android.support")
        exclude(group = "com.tencent", module = "mmkv")
    }
    // The Onyx SDK calls hidden Android APIs; exempted at startup (Android 12 blocks them otherwise).
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    // On-device handwriting recognition for chapter titles (reads strokes, not images; needs Play services).
    implementation("com.google.mlkit:digital-ink-recognition:19.0.0")
    // RxJava 2, which the Onyx SDK runs on.
    implementation("io.reactivex.rxjava2:rxjava:2.2.21")
    implementation("io.reactivex.rxjava2:rxandroid:2.1.1")
    // Google Drive upload (SPEC §7): AuthorizationClient for the drive.file token; WorkManager
    // (already here through ML Kit) to upload on Wi-Fi in the background.
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    implementation("androidx.work:work-runtime:2.7.1")

    // Renders views and ink to PNG on the JVM (native graphics) — our substitute for a device.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
