// Top-level build file. Versions are pinned here so the GitHub Actions
// build is reproducible: AGP 8.7.3 + Gradle 8.9 + Kotlin/Compose 2.0.21 +
// Chaquopy 17.2.0 (supports AGP 7.3-9.5, Python 3.12, min API 24, 16 KB devices).
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.chaquo.python") version "17.2.0" apply false
}
