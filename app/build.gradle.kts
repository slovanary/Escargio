plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bill.escargo"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bill.escargo"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-location:21.0.1")
    implementation("org.maplibre.gl:android-sdk:11.7.0")
    implementation("com.github.protomaps:pmtiles:0.5.0")
    implementation("com.github.protomaps:pmtiles:0.5.0")
}
