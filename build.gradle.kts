// Top-level build file for Zeno TV.
// AGP 9.5.3 has built-in Kotlin: the org.jetbrains.kotlin.android plugin
// must NOT be applied anywhere (fatal in AGP 9+). KGP 2.4.21 and KSP
// 2.3.14 are pinned via the buildscript classpath — the official AGP 9
// upgrade path for using a KGP/KSP newer than AGP's bundled default.
// Latest stable versions (verified 2026-11-30): Kotlin 2.4.21, AGP 9.5.3,
// KSP 2.3.14 (unprefixed since KSP 2.3.0 — no longer tied to the Kotlin version).
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
        classpath("com.google.devtools.ksp:symbol-processing-gradle-plugin:2.3.14")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}
