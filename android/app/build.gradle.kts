import java.io.FileInputStream
import java.util.Properties
import org.gradle.api.tasks.Sync

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProps = Properties()
val keystorePropsFile = rootProject.file("keystore.properties")
if (keystorePropsFile.exists()) {
    FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
}

// Fail with an actionable message instead of AGP's cryptic
// 'SigningConfig "release" is missing required property "storeFile"'.
// The keystore is deliberately git-ignored — see README → Android APK.
gradle.taskGraph.whenReady {
    val wantsRelease = gradle.startParameter.taskNames.any {
        it.contains("release", ignoreCase = true) ||
            it.equals("assemble", ignoreCase = true) ||
            it.equals("bundle", ignoreCase = true) ||
            it.equals("build", ignoreCase = true)
    }
    if (wantsRelease) {
        check(keystorePropsFile.exists()) {
            "Release build requires android/keystore.properties with " +
                "storeFile/storePassword/keyAlias/keyPassword. It is git-ignored on purpose, " +
                "so a fresh clone cannot rebuild the published APK — restore it from your backup " +
                "(the same key is required for users to update in place)."
        }
    }
}

val webRoot = rootProject.projectDir.parentFile
val generatedWebAssets = layout.buildDirectory.dir("generated/webassets")
val syncWebAssets = tasks.register<Sync>("syncWebAssets") {
    from(webRoot) {
        include(
            "index.html",
            "remote.html",
            "sw.js",
            "manifest.webmanifest",
            "icon.svg",
            "icon-192.png",
            "icon-512.png",
            "hls.min.js",
            "qrcode.js"
        )
    }
    into(generatedWebAssets.map { it.dir("www") })
}

android {
    namespace = "com.tuner.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tuner.app"
        minSdk = 21
        targetSdk = 34
        versionCode = 10
        versionName = "2.3.1"
    }

    sourceSets.getByName("main").assets.srcDir(generatedWebAssets)

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
            // v1 is needed by older devices/installers; v2/v3 for modern Android.
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.10.0")
}

tasks.named("preBuild").configure { dependsOn(syncWebAssets) }
