plugins {
    id("com.android.application") version "8.10.1"
    kotlin("android") version "2.1.21"
    kotlin("plugin.compose") version "2.1.21"
}
val keystore: String? = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
android {
    namespace = "dj.raidio.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "dj.raidio.app"
        minSdk = 26
        targetSdk = 35
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = "0.1.$versionCode"
    }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: storePassword
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric downloads Android itself, and Maven Central often refuses build servers. This is Google's mirror of it.
        unitTests.all { it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2") }
    }
}
dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2025.05.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Spotify's App Remote SDK is only published as a file: https://github.com/spotify/android-sdk
    implementation(files("libs/spotify-app-remote/spotify-app-remote-release-0.8.0.aar"))
    implementation("com.spotify.android:auth:5.0.0")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
