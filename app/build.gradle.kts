plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ultrapanorama.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ultrapanorama.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2-stitching"
        // OpenCV adds about 20 MB per processor type; every current phone is arm64.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("org.opencv:opencv:4.9.0")
    testImplementation("junit:junit:4.13.2")
    // The same OpenCV version built for desktops, so the stitcher can be tested without a phone.
    testImplementation("org.openpnp:opencv:4.9.0-0")
}
