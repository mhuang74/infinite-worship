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
