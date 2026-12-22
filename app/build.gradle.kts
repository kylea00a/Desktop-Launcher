plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.desklauncher"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.desklauncher"
        minSdk = 26
        targetSdk = 34
        versionCode = runNumber
        versionName = "0.2.$runNumber"
    }

    signingConfigs {
        getByName("debug") {
            // A fixed debug key, so each new build installs over the last one.
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("standard") { dimension = "edition" }
        create("bars") { dimension = "edition" }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("debug") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
