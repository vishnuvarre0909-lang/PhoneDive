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
        versionCode = 3
        versionName = "1.2"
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
