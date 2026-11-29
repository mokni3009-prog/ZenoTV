plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.zenotv.app"
    // compileSdk 36 is required by libVLC 3.7.8 (its AAR declares
    // minCompileSdk 36); targetSdk is 36 (latest, per plan §33).
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zenotv.app"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        // Restrict packaged native libraries to the two ARM ABIs.
        // This is what actually limits the UNIVERSAL apk: the splits
        // include() list below only limits the per-ABI split APKs.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildToolsVersion = "36.0.0"

    // Universal APK: ONE file with both ARM ABIs (arm64-v8a + armeabi-v7a)
    // so the same APK installs on 64-bit and 32-bit phones, tablets and
    // TV boxes. Per-ABI splits are still produced, but only the universal
    // APK is published on the release.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            // Release keystore is decoded from the RELEASE_KEYSTORE_BASE64
            // GitHub secret at build time; never committed to the repo.
            val keystorePath = System.getenv("RELEASE_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storeType = "PKCS12"
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (!System.getenv("RELEASE_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.guava:guava:32.1.2-android")

    // Media compat — NotificationCompat.MediaStyle for the playback
    // notification (framework MediaSession token).
    implementation("androidx.media:media:1.7.0")

    // Media3 — primary engine (ExoPlayer) + media session (background
    // playback + notification) + UI surface.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-extractor:1.11.1")

    // libVLC — secondary engine: sole fallback for rare formats, corrupt
    // files, RTSP/MMS, ISO/DVD. ExoPlayer stays the default engine.
    implementation("org.videolan.android:libvlc-all:3.7.8")

    // Room — the single local database: resume positions, favorites,
    // watch history, ratings, playlists, sources, EPG cache.
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // OkHttp — M3U/EPG/subtitle downloads, in-app updater, error reports.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    // DNS-over-HTTPS (plan 12-ج): the selected DNS provider.
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.5.1")

    // Media3 OkHttp data source (plan 12-ج + 12-ب): ExoPlayer's HTTP
    // through OkHttp, so it uses the selected DNS + the VLC User-Agent.
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")

    // Chromecast — Cast SDK (sender): cast video to TV, phone stays remote.
    implementation("com.google.android.gms:play-services-cast-framework:21.4.0")

    // SMB — LAN browsing (jcifs-ng): NAS / Windows shares / FTP roots.
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.9")
}
