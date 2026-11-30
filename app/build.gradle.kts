plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.zenotv.app"
    // compileSdk 36 (latest platform in the SDK repository — there is
    // no android-37 platform yet): core-ktx 1.19.1, OkHttp 5.5.1 and
    // mediarouter (via Cast 23) declare minCompileSdk 37, so those
    // three stay pinned to their newest SDK-36-compatible stable
    // versions (see below); libVLC 3.7.8 needs minCompileSdk 36.
    // targetSdk is 36 (latest runtime behavior, per plan §33)
    // and minSdk stays 23.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zenotv.app"
        minSdk = 23
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"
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

    sourceSets {
        getByName("main") {
            // mpv native libraries live here (renamed libmpv_* — see
            // MpvEngine.kt): arm64-v8a + armeabi-v7a, same file set in
            // both ABIs. libVLC comes from its AAR, never from here.
            // (srcDirs() is deprecated in Gradle 9 and fails script
            // compilation — `directories` is the replacement API: a
            // set of path strings, same src/main/jniLibs as before.)
            jniLibs.directories.add("src/main/jniLibs")
        }
    }
}

dependencies {
    // Pinned at 1.18.0: 1.19.x declares minCompileSdk 37 in its AAR
    // metadata and there is no android-37 platform in the SDK
    // repository yet (verified 2026-11-30) — 1.18.0 is the newest
    // stable core-ktx that builds against compileSdk 36.
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.guava:guava:33.8.0-android")

    // Media compat — NotificationCompat.MediaStyle for the playback
    // notification (framework MediaSession token).
    implementation("androidx.media:media:1.8.0")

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
    // Pinned at 5.4.0: 5.5.x declares minCompileSdk 37 in its AAR
    // metadata and there is no android-37 platform in the SDK
    // repository yet (verified 2026-11-30) — 5.4.0 is the newest
    // stable OkHttp that builds against compileSdk 36.
    implementation("com.squareup.okhttp3:okhttp:5.4.0")

    // DNS-over-HTTPS (plan 12-ج): the selected DNS provider.
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.4.0")

    // Media3 OkHttp data source (plan 12-ج + 12-ب): ExoPlayer's HTTP
    // through OkHttp, so it uses the selected DNS + the VLC User-Agent.
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")

    // Chromecast — Cast SDK (sender): cast video to TV, phone stays remote.
    // Pinned at 21.4.0: Cast 22.x/23.x pull a beta mediarouter
    // (1.8.0-beta01 / 1.9.0-beta01) and that mediarouter declares
    // minCompileSdk 37 in its AAR metadata (verified 2026-11-30
    // from the 23.0.0 POM + the 1.9.0-beta01 AAR); there is no
    // android-37 platform in the SDK repository yet. 21.4.0 is the
    // newest Cast version that builds against compileSdk 36.
    implementation("com.google.android.gms:play-services-cast-framework:21.4.0")

    // SMB — LAN browsing (jcifs-ng): NAS / Windows shares / FTP roots.
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
}

// ---------------------------------------------------------------------------
// Native-library audit (plan §12 — FFmpeg isolation, build gate).
// Runs before every packaging task and FAILS the build on:
//  1. a missing mpv library in either ABI (libmpv.so must exist in
//     both arm64-v8a and armeabi-v7a, or the universal APK lies);
//  2. different .so file sets between the two ABIs;
//  3. any .so name that collides with the libVLC AAR's names
//     (libvlc.so / libvlcjni.so / libc++_shared.so) — mpv's FFmpeg
//     libraries were renamed to libmpv_* precisely so this never
//     happens.
// Deliberately NO `pickFirsts` anywhere: a name clash is fixed in
// the setup, never silently hidden by picking one copy (§12-e).
// ---------------------------------------------------------------------------
val VLC_SO_NAMES = setOf("libvlc.so", "libvlcjni.so", "libc++_shared.so")
val MPV_REQUIRED_SO = listOf(
    "libmpv.so", "libmpv_player.so",
    "libmpv_avcodec.so", "libmpv_avdevice.so", "libmpv_avfilter.so",
    "libmpv_avformat.so", "libmpv_avutil.so",
    "libmpv_swresample.so", "libmpv_swscale.so", "libmpv_cxx_shared.so"
)

tasks.register("auditNativeLibs") {
    group = "verification"
    description = "Fails the build if the mpv/VLC native libraries collide or are incomplete."
    doLast {
        // Keep this a Directory: `java.io.File` cannot be written
        // qualified as `java.io.File(...)` in a Kotlin DSL build script
        // (`java` resolves to the Java plugin extension, so `io` is
        // unresolved) — use Directory.dir(abi).asFile instead.
        val jniLibs = layout.projectDirectory.dir("src/main/jniLibs")
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        val sets = mutableMapOf<String, Set<String>>()
        for (abi in abis) {
            val dir = jniLibs.dir(abi).asFile
            if (!dir.isDirectory) {
                throw GradleException(
                    "auditNativeLibs: missing jniLibs/$abi — mpv needs both ABIs"
                )
            }
            val names = dir.listFiles()
                ?.filter { it.name.endsWith(".so") }
                ?.map { it.name }?.toSet() ?: emptySet()
            sets[abi] = names
            for (name in names) {
                if (name in VLC_SO_NAMES) {
                    throw GradleException(
                        "auditNativeLibs: $abi/$name collides with a libVLC " +
                            "AAR library — rename it with the libmpv_ prefix (§12)"
                    )
                }
            }
            val missing = MPV_REQUIRED_SO - names
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "auditNativeLibs: missing mpv libraries in $abi: $missing"
                )
            }
        }
        if (sets["arm64-v8a"] != sets["armeabi-v7a"]) {
            throw GradleException(
                "auditNativeLibs: .so file sets differ between ABIs: " +
                    "arm64-v8a=${sets["arm64-v8a"]} " +
                    "armeabi-v7a=${sets["armeabi-v7a"]}"
            )
        }
        println(
            "auditNativeLibs: OK — ${sets["arm64-v8a"]!!.size} .so files, " +
                "identical in arm64-v8a + armeabi-v7a, no VLC name collision."
        )
    }
}

tasks.matching { it.name.startsWith("package") }.configureEach {
    dependsOn("auditNativeLibs")
}
