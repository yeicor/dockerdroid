plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.trim().orEmpty()
val releaseKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.trim().orEmpty()
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")?.trim().orEmpty()
val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.trim().orEmpty()
val releaseSigningValues = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val hasReleaseSigning = releaseSigningValues.all { it.isNotEmpty() }
if (releaseSigningValues.any { it.isNotEmpty() } && !hasReleaseSigning) {
    throw GradleException(
        "Set all of ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, " +
            "ANDROID_KEY_ALIAS and ANDROID_KEY_PASSWORD to sign release builds."
    )
}
if (hasReleaseSigning && !file(releaseKeystorePath).isFile) {
    throw GradleException("ANDROID_KEYSTORE_PATH does not point to a file: $releaseKeystorePath")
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
        versionCode = 6
        versionName = "0.0.2"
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

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            // Published builds are signed with the stable release keystore from
            // CI secrets. Local/dev release builds without those variables keep
            // using the debug keystore so they can't accidentally masquerade as
            // an updatable release.
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
