plugins {
    id("com.android.application")
}

android {
    namespace = "com.yg.win2k"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.yg.win2k"
        minSdk = 26
        targetSdk = 28
        versionCode = 57
        versionName = "1.29.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += listOf("zst", "so", "i386", "zstd", "bin", "rom", "en-us", "so.0", "so.1", "so.3", "so.5", "so.6")
    }
}

