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
        versionCode = 4
        versionName = "2.1.0"

        // Public Cloudflare Worker origin used strictly for API / D1 sync and C2B queue polling.
        // The WebView HTML source is always bundled locally at file:///android_asset/www/index.html.
        val defaultWorkerUrl = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
        val propWorkerUrl = (project.findProperty("CF_WORKER_BASE_URL") as? String)?.trim()
        val envWorkerUrl = System.getenv("CF_WORKER_BASE_URL")?.trim()
        val rawWorkerUrl = (if (!propWorkerUrl.isNullOrBlank()) propWorkerUrl else envWorkerUrl ?: "")
            .replace("\"", "")
            .trim()
            .trimEnd('/')
        val workerUrl = if (rawWorkerUrl.isNotBlank()) rawWorkerUrl else defaultWorkerUrl
        val syncToken = (System.getenv("DEVICE_SYNC_TOKEN") ?: "").replace("\"", "")
        val aggUrl = (System.getenv("AGGREGATOR_ROUTE_B_URL") ?: "").replace("\"", "")

        buildConfigField("String", "CF_WORKER_BASE_URL", "\"$workerUrl\"")
        buildConfigField("String", "DEVICE_SYNC_TOKEN", "\"$syncToken\"")
        buildConfigField("String", "AGGREGATOR_ROUTE_B_URL", "\"$aggUrl\"")
        buildConfigField("String", "DIALING_MSISDN", "\"0181678731\"")
        buildConfigField("int", "PREFERRED_SIM_SLOT", "1")
        buildConfigField("String", "MPESA_TILL", "\"1731432\"")
        buildConfigField("String", "MPESA_SHORTCODE", "\"1260696\"")
        buildConfigField("boolean", "ROUTE_B_ENABLED_DEFAULT", "false")
    }

    buildFeatures {
        buildConfig = true
    }

    // Preserve all bundled dashboard screens, assets, icons, fonts, and diagnostics uncompressed.
    androidResources {
        noCompress += listOf("html", "js", "css", "json", "png", "sql", "md", "woff2", "ttf")
    }

    // Keep native libraries unstripped and packaged cleanly without shrinking.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += listOf("**/*.so")
        }
        resources {
            excludes += listOf()
        }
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
            isShrinkResources = false
            val ks = System.getenv("ANDROID_KEYSTORE_FILE")
            if (!ks.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("debug") {
            isMinifyEnabled = false
            isShrinkResources = false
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
