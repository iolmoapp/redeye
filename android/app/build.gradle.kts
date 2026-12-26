plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionName = System.getenv("REDEYE_VERSION")
    ?.trim()
    ?.removePrefix("v")
    ?.takeIf { it.isNotEmpty() }
    ?: "1.2.3"

val appVersionCode = appVersionName
    .split(".")
    .mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
    .let { parts ->
        val major = parts.getOrElse(0) { 1 }
        val minor = parts.getOrElse(1) { 0 }
        val patch = parts.getOrElse(2) { 0 }
        (major * 10000) + (minor * 100) + patch
    }

android {
    namespace = "com.iolmoapp.redeye"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.iolmoapp.redeye"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    val ksPath = System.getenv("REDEYE_ANDROID_KEYSTORE")
    val ksPass = System.getenv("REDEYE_ANDROID_KEYSTORE_PASS")
    val ksAlias = System.getenv("REDEYE_ANDROID_KEY_ALIAS")
    val ksKeyPass = System.getenv("REDEYE_ANDROID_KEY_PASS")

    signingConfigs {
        if (!ksPath.isNullOrBlank() && file(ksPath).exists() && !ksPass.isNullOrBlank() && !ksAlias.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass ?: ksPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Google's Maven Central mirror avoids intermittent repo1.maven.org HTTP failures on CI runners.
                it.systemProperty(
                    "robolectric.dependency.repo.url",
                    "https://maven-central.storage-download.googleapis.com/maven2"
                )
            }
        }
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
