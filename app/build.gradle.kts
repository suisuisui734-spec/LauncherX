plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    androidResources {
        noCompress += listOf("txz", "tzst", "zst")
    }

    sourceSets {
        getByName("main").assets.srcDir("src/main/assets")
    }

    namespace = "com.suisuisui.launcherx"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.suisuisui.launcherx"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("com.github.luben:zstd-jni:1.5.6-9")
    testImplementation("junit:junit:4.13.2")
}
