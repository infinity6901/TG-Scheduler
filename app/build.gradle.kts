import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.chaquo.python")
}

/** Quotes [value] as a valid Java string literal so quotes, backslashes and newlines cannot break BuildConfig. */
fun javaStringLiteral(value: String): String {
    val sb = StringBuilder("\"")
    for (c in value) {
        when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}

val releaseStoreFilePath = System.getenv("RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = releaseStoreFilePath != null &&
    !System.getenv("RELEASE_STORE_PASSWORD").isNullOrBlank() &&
    !System.getenv("RELEASE_KEY_ALIAS").isNullOrBlank() &&
    !System.getenv("RELEASE_KEY_PASSWORD").isNullOrBlank()

android {
    namespace = "com.infinity.dailygroupmessenger"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.infinity.dailygroupmessenger"
        minSdk = 26
        targetSdk = 35
        ndk {
            // Chaquopy requires abiFilters on the variant. Python 3.13 is 64-bit only:
            // arm64-v8a for the OnePlus Nord 3, x86_64 for the CI emulator.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        // CI: GITHUB_RUN_NUMBER keeps versionCode increasing so signed releases can update each other
        versionCode = (System.getenv("VERSION_CODE") ?: System.getenv("GITHUB_RUN_NUMBER"))?.toIntOrNull() ?: 1
        versionName = "1.0.0"

        // Env-driven per-bot defaults: each bot instance = its own build/run environment.
        //   DAILY_BOT_PAUSED, DAILY_BOT_SHUFFLE_GROUPS, DAILY_BOT_API_ID, DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC,
        //   DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC, DAILY_BOT_API_HASH, DAILY_BOT_WINDOW_START, DAILY_BOT_WINDOW_END,
        //   DAILY_BOT_MESSAGE, DAILY_BOT_GROUPS, DAILY_BOT_TOKEN, DAILY_BOT_ENABLED
        buildConfigField("boolean", "DAILY_BOT_PAUSED", (System.getenv("DAILY_BOT_PAUSED")?.toBooleanStrictOrNull() ?: false).toString())
        buildConfigField("boolean", "DAILY_BOT_SHUFFLE_GROUPS", (System.getenv("DAILY_BOT_SHUFFLE_GROUPS")?.toBooleanStrictOrNull() ?: false).toString())
        buildConfigField("int", "DAILY_BOT_API_ID", (System.getenv("DAILY_BOT_API_ID")?.toIntOrNull() ?: 0).toString())
        buildConfigField("int", "DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC", (System.getenv("DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC")?.toIntOrNull() ?: 3).toString())
        buildConfigField("int", "DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC", (System.getenv("DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC")?.toIntOrNull() ?: 8).toString())
        buildConfigField("String", "DAILY_BOT_API_HASH", javaStringLiteral(System.getenv("DAILY_BOT_API_HASH") ?: ""))
        buildConfigField("String", "DAILY_BOT_WINDOW_START", javaStringLiteral(System.getenv("DAILY_BOT_WINDOW_START") ?: "09:00"))
        buildConfigField("String", "DAILY_BOT_WINDOW_END", javaStringLiteral(System.getenv("DAILY_BOT_WINDOW_END") ?: "21:00"))
        buildConfigField("String", "DAILY_BOT_MESSAGE", javaStringLiteral(System.getenv("DAILY_BOT_MESSAGE") ?: ""))
        buildConfigField("String", "DAILY_BOT_GROUPS", javaStringLiteral(System.getenv("DAILY_BOT_GROUPS") ?: ""))
        buildConfigField("String", "DAILY_BOT_TOKEN", javaStringLiteral(System.getenv("DAILY_BOT_TOKEN") ?: ""))
        buildConfigField("boolean", "DAILY_BOT_ENABLED", (System.getenv("DAILY_BOT_ENABLED")?.toBooleanStrictOrNull() ?: true).toString())
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseStoreFilePath!!)
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // Sign debug builds with the same release keystore as release builds when available
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                // Release ships arm64-v8a only (the OnePlus Nord 3 target); x86_64 is emulator-only.
                abiFilters.clear()
                abiFilters += "arm64-v8a"
            }
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

chaquopy {
    defaultConfig {
        // Embedded CPython for stdlib-only user bot scripts. No pip packages are bundled, so the
        // build never needs network access to PyPI and the APK stays as small as possible.
        version = "3.13"
        // CI/dev can pin the build-time interpreter used by Chaquopy (must be Python 3.13.x).
        System.getenv("CHAQUOPY_BUILD_PYTHON")?.takeIf { it.isNotBlank() }?.let {
            buildPython(it)
        }
        pyc {
            src = false
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Prebuilt TDLib Android AAR (org.drinkless.tdlib.*) via JitPack
    implementation("com.github.tdlibx:td:1.8.56")

    testImplementation("junit:junit:4.13.2")
}
