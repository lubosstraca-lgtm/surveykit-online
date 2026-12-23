import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Not in git. Every update must be signed with the same key, otherwise Android refuses to install it over the old one.
val signing = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "online.surveykit.scan"
    compileSdk = 35
    defaultConfig {
        applicationId = "online.surveykit.scan"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.5"
        // OpenCV is large, and all phones with depth from ARCore are 64-bit.
        ndk { abiFilters += "arm64-v8a" }
    }
    if (signing.isNotEmpty()) signingConfigs.create("release") {
        storeFile = rootProject.file(signing.getProperty("storeFile"))
        storePassword = signing.getProperty("storePassword")
        keyAlias = signing.getProperty("keyAlias")
        keyPassword = signing.getProperty("keyPassword")
    }
    buildTypes { release { signingConfig = signingConfigs.findByName("release") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.ar:core:1.58.0")
    implementation("org.opencv:opencv:4.9.0")
    implementation("androidx.core:core:1.15.0")
}
