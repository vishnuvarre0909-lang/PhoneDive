plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.phonedive.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.phonedive.app"
        minSdk = 30          // Android 11+: needed for accessibility screenshots
        targetSdk = 34
        versionCode = 11
        versionName = "2.2.1"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // The build server keeps one key so that updates install over each other
    val key = rootProject.file("signing/phonedive.keystore")
    if (key.exists()) signingConfigs.getByName("debug") {
        storeFile = key
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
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
    // Offline speech engine that waits for the word "Dive" (Apache 2.0)
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
}
