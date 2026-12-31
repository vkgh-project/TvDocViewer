plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()

android {
    namespace = "com.tvdocviewer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tvdocviewer"
        minSdk = 28
        targetSdk = 34
        versionCode = (ciRunNumber ?: 1) + 10
        versionName = if (ciRunNumber != null) "1.0.$ciRunNumber" else "1.0.dev"
    }

    signingConfigs {
        getByName("debug") {
            val fixedKeystore = file("debug-signing.p12")
            if (fixedKeystore.exists()) {
                storeFile = fixedKeystore
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "tvdocdebug"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
