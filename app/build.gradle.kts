plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "vip.azar.dudutv"
    compileSdk = 35

    defaultConfig {
        applicationId = "vip.azar.dudutv"
        minSdk = 23
        targetSdk = 34
        // CI passes -Pdudu.versionCode=<run number + 100>; the update server compares against it.
        val code = (project.findProperty("dudu.versionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = code
        versionName = "1.0.$code"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        // The signing key is never in the repo: CI writes it from the DUDU_KEYSTORE_B64 secret to the
        // file named in DUDU_KEYSTORE. The same key must sign every build, or TVs can't install updates.
        getByName("debug") {
            val ks = System.getenv("DUDU_KEYSTORE")?.takeIf { it.isNotBlank() && file(it).exists() }
            storeFile = if (ks != null) file(ks) else file("debug.keystore")
            storePassword = System.getenv("DUDU_KEYSTORE_PASS") ?: "android"
            keyAlias = System.getenv("DUDU_KEY_ALIAS") ?: "androiddebugkey"
            keyPassword = System.getenv("DUDU_KEY_PASS") ?: "android"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation("dev.g000sha256:tdl-coroutines:18.0.0")

    implementation(platform("androidx.compose:compose-bom:2025.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.tv:tv-material:1.0.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("androidx.media3:media3-exoplayer:1.6.1")
    implementation("androidx.media3:media3-ui:1.6.1")
    implementation("androidx.media3:media3-session:1.6.1")

    implementation("androidx.media3:media3-exoplayer-hls:1.6.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.6.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
