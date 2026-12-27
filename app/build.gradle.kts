import java.io.File
import java.util.Properties

plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
}

android {
    namespace = "dev.padear.audio"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "dev.padear.audio"
        minSdk = 26
        targetSdk = 37
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "1.0"
    }

    buildFeatures { compose = true }

    signingConfigs {
        val keystorePropsFile = rootProject.file("keystore.properties")
        val keystoreProps = Properties().apply {
            if (keystorePropsFile.isFile) {
                keystorePropsFile.inputStream().use { load(it) }
            }
        }
        val storePath = System.getenv("SIGN_STORE_FILE")?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
        val storePass = System.getenv("SIGN_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
        val alias = System.getenv("SIGN_KEY_ALIAS")?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
        val keyPass = System.getenv("SIGN_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }

        val debugSigning = getByName("debug")
        create("release") {
            if (storePath != null && storePass != null && alias != null && keyPass != null) {
                storeFile = File(storePath).let { if (it.isAbsolute) it else rootProject.file(storePath) }
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            } else {
                initWith(debugSigning)
            }
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("release")
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    testImplementation("androidx.test:core:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
