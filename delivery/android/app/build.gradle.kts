import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.infiniteworship.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.infiniteworship.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"

        val bffBaseUrl = providers.gradleProperty("iw.bffBaseUrl")
            .orElse("https://infinite-worship.michaelhuang.xyz")
            .get()
            .trimEnd('/')
        buildConfigField("String", "BFF_BASE_URL", "\"$bffBaseUrl\"")

        val adminCode = providers.gradleProperty("iw.adminCode")
            .orElse("24681357")
            .get()
        buildConfigField("String", "ADMIN_CODE", "\"$adminCode\"")

        val gitCommit = try {
            val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                .directory(rootProject.projectDir)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor() == 0 && output.isNotEmpty()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val buildTime = DateTimeFormatter.ISO_INSTANT.format(
            Instant.now().truncatedTo(ChronoUnit.SECONDS),
        )
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        // Keep the large bundled CJK TTC file-backed/mmap-able so Typeface
        // does not copy ~17 MB into private native heap at first use.
        noCompress += "ttc"
    }

    testOptions {
        unitTests {
            all {
                it.systemProperty("user.language", "en")
                it.systemProperty("user.country", "US")
                it.systemProperty("user.timezone", "UTC")
            }
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
