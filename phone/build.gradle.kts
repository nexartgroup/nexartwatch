plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "de.mb.tagesring.phone"
    compileSdk = 36

    defaultConfig {
        // Gleiche Paket-ID und gleicher Schlüssel wie die Uhr-App: nur dann verbindet der Data Layer beide
        applicationId = "de.mb.tagesring"
        minSdk = 30
        targetSdk = 36
        versionCode = 7
        versionName = "4.3"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    lint {
        checkReleaseBuilds = false
    }

    // Gemeinsame Vereinbarung mit der Uhr-App
    sourceSets["main"].java.srcDir("../shared/src/main/kotlin")
}

// Die Uhr-App (Release) steckt als Asset in der Handy-App; von dort wird sie per Wireless-ADB auf die Uhr installiert
val copyWatchApk = tasks.register<Copy>("copyWatchApk") {
    dependsOn(":watch:assembleRelease")
    from(project(":watch").layout.buildDirectory.file("outputs/apk/release/watch-release.apk"))
    rename { "watch.apk" }
    into(layout.buildDirectory.dir("generated/watchApk/assets"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/watchApk/assets"))
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) dependsOn(copyWatchApk)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.work:work-runtime-ktx:2.10.3")
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    // Uhr-App und Watchface ohne PC per Wireless-ADB installieren (libadb-android: GPL-3.0+ oder Apache-2.0)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
