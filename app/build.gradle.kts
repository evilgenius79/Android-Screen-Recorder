import java.util.Properties

plugins {
    id("com.android.application")
}

// Optional release signing: put storeFile / storePassword / keyAlias / keyPassword
// in keystore.properties at the repo root. Without it, release builds are signed
// with the local debug key so `./gradlew assembleRelease` still gives an installable APK.
val keystoreFile = rootProject.file("keystore.properties")
val keystore = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}

android {
    namespace = "com.evilgenius79.screenrecorder"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.evilgenius79.screenrecorder"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        if (keystoreFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging {
        resources {
            // Kotlin reflection metadata; nothing here uses reflection.
            excludes += setOf("**/*.kotlin_builtins", "META-INF/*.version", "kotlin-tooling-metadata.json")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// No dependencies on purpose: the app uses only the Android framework.
