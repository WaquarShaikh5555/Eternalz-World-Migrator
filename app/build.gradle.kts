plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

android {
    namespace = "com.eternalz.worldmigrator"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.eternalz.worldmigrator"
        // Chaquopy 17 requires API 24+. API 26 needlessly excluded Android 7 devices.
        minSdk = 24
        targetSdk = 35
        versionCode = 6
        versionName = "1.0.5"

        // Phones use arm64-v8a; x86_64 covers standard Android emulators.
        // Chaquopy's Python 3.12 runtime is 64-bit only.
        ndk {
            abiFilters.add("arm64-v8a")
            abiFilters.add("x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments.add("-DANDROID_STL=c++_shared")
                // Required with NDK 27 so 64-bit .so files are 16 KB page aligned.
                arguments.add("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    // One stable signing key for every build (including debug), committed
    // on purpose: the in-app updater downloads the next APK and installs
    // it over the current one, which Android only allows when the signing
    // certificate is unchanged. CI debug keys differ per run, so without
    // this every update would need an uninstall first. This key only ever
    // signs this sideloaded app; see README.
    signingConfigs {
        create("release") {
            storeFile = file("../signing/release.keystore")
            storePassword = "eternalz-release"
            keyAlias = "eternalz"
            keyPassword = "eternalz-release"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            // Chaquopy + reflection-heavy Python stack: no shrinking for now.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            // Extract .so files so Python's ctypes can dlopen libmcleveldb.so by name.
            useLegacyPackaging = true
        }
    }
    externalNativeBuild {
        cmake {
            path = file("CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

// Chaquopy >= 15 DSL (see chaquo.com docs): version lives on defaultConfig.
// Stdlib only (ctypes, zipfile, hashlib, struct, fcntl): no pip packages.
chaquopy {
    defaultConfig {
        version = "3.12"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
