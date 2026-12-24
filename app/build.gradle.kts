plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val geoapifyApiKey = providers.gradleProperty("GEOAPIFY_API_KEY").orElse("").get()

android {
    namespace = "fr.proxi.wake"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        buildConfigField("String", "GEOAPIFY_API_KEY", "\"$geoapifyApiKey\"")
        applicationId = "fr.proxi.wake"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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
    implementation("org.osmdroid:osmdroid-android:6.1.20")
}
