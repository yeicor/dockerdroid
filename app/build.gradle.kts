plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.github.yeicor.dockerdroid"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.github.yeicor.dockerdroid"
        minSdk = 26
        // targetSdk 28 keeps the untrusted_app_27 SELinux domain and W^X
        // exemption needed to execute the extracted rootd helper binary from
        // the app private files directory on modern Android/LineageOS. This
        // app is sideloaded and requires root via su (Magisk, KernelSU or
        // APatch) for the Docker daemon.
        targetSdk = 28
        versionCode = 5
        versionName = "2.2.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    lint {
        // targetSdk 28 is intentional: it keeps untrusted_app_27/W^X so the
        // privileged helper can execute from app-private storage. The app is
        // sideloaded, not distributed through Google Play.
        disable += "ExpiredTargetSdkVersion"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            // Sideload builds reuse the local debug keystore so updates install
            // over the debug-signed install while shipping a non-debuggable APK.
            // Use a private keystore when distributing to other users.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
