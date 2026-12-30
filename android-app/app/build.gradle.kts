plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.scanfordzion.bingwa"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.scanfordzion.bingwa"
        minSdk = 26 // Required for TelephonyManager.sendUssdRequest()
        targetSdk = 35
        versionCode = 2
        versionName = "2.0.0"

        // Read from Gradle property or environment at build time; keep secrets out of source code.
        val rawWorkerUrl = (project.findProperty("CF_WORKER_BASE_URL") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("CF_WORKER_BASE_URL")
        val workerUrl = (rawWorkerUrl ?: "")
            .replace("\"", "")
            .trim()
            .trimEnd('/')
            .ifBlank { "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev" }
        val syncToken = (System.getenv("DEVICE_SYNC_TOKEN") ?: "").replace("\"", "")
        val aggUrl = (System.getenv("AGGREGATOR_ROUTE_B_URL") ?: "").replace("\"", "")

        buildConfigField("String", "CF_WORKER_BASE_URL", "\"$workerUrl\"")
        buildConfigField("String", "DEVICE_SYNC_TOKEN", "\"$syncToken\"")
        buildConfigField("String", "AGGREGATOR_ROUTE_B_URL", "\"$aggUrl\"")
        buildConfigField("String", "MPESA_TILL", "\"1731432\"")
        buildConfigField("String", "MPESA_SHORTCODE", "\"1260696\"")
        buildConfigField("boolean", "ROUTE_B_ENABLED_DEFAULT", "false")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val keystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")
            if (!keystoreFile.isNullOrBlank()) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            val ks = System.getenv("ANDROID_KEYSTORE_FILE")
            if (!ks.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("debug") {
            applicationIdSuffix = ".debug"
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
}
