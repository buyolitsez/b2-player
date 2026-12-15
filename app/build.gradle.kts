// Bump when shipping notable features. The third number is the commit count of HEAD (checkout needs full history).
val baseVersion = "0.7"
val commitCount = providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
// versionCode is the commit time of HEAD in minutes: unlike the commit count, it doesn't drop when a branch is squash-merged.
val commitMinutes = providers.exec { commandLine("git", "log", "-1", "--format=%ct") }.standardOutput.asText.get().trim().toLong().div(60).toInt()

// FFmpeg's APE decoder alone, built once (src/main/jni/build-ffmpeg.sh).
val ffmpegApeDir = layout.buildDirectory.dir("ffmpeg-ape")

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.buyolitsez.b2player"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.buyolitsez.b2player"
        minSdk = 29
        targetSdk = 36
        versionCode = commitMinutes
        versionName = "$baseVersion.$commitCount"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { ndkBuild { arguments += "FFMPEG=${ffmpegApeDir.get().asFile}" } }
    }
    // CI signs with the Mac's debug key from a file named by DEBUG_KEYSTORE_FILE, so the phone accepts updates.
    signingConfigs { getByName("debug") { System.getenv("DEBUG_KEYSTORE_FILE")?.let { storeFile = file(it) } } }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // APE decoding (Ape.kt): jni/ape.c with FFmpeg's APE decoder built by the ffmpegApe task.
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }
    // The Claude SDK's dependencies ship the same license and manifest files.
    packaging { resources { excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/versions/9/OSGI-INF/MANIFEST.MF") } }
}

val ffmpegApe = tasks.register<Exec>("ffmpegApe") {
    val ndk = androidComponents.sdkComponents.ndkDirectory
    inputs.file("src/main/jni/build-ffmpeg.sh")
    outputs.dir(ffmpegApeDir)
    doFirst { commandLine("sh", "src/main/jni/build-ffmpeg.sh", ndk.get().asFile, ffmpegApeDir.get().asFile) }
}
tasks.configureEach { if (name.startsWith("configureNdkBuild") || name.startsWith("buildNdkBuild")) dependsOn(ffmpegApe) }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val media3 = "1.9.0"
dependencies {
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-database:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:$media3+1") // ALAC and other codecs the phone lacks
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("androidx.palette:palette:1.1.0")
    implementation("dev.chrisbanes.haze:haze-android:1.7.3") // blur behind the mini player and tabs
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("com.google.guava:guava:33.8.0-android")
    implementation(project(":core"))
}
