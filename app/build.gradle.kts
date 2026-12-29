import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.davermorgan.lostandphoned"
    compileSdk = 35

    defaultConfig {
        // Effectively permanent once published: changing it makes a different app.
        applicationId = "io.github.davermorgan.lostandphoned"
        minSdk = 21
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1.$versionCode"
    }

    // A stable key lets a new build install over the old one. See README, "Signing".
    val keystore = System.getenv("LP_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (keystore != null) create("stable") {
            storeFile = keystore
            storePassword = System.getenv("LP_KEYSTORE_PASSWORD")
            keyAlias = "lostandphoned"
            keyPassword = System.getenv("LP_KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("stable") ?: signingConfigs.getByName("debug")
        }
    }
    // Targets Android 14 on purpose; this check only matters for the Play Store.
    lint { checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_1_8) } }

dependencies {
    testImplementation("junit:junit:4.13.2")
}
