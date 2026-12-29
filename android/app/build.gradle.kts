import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional release signing: copy keystore.properties.example -> keystore.properties
// (see docs/BUILD.md). Without it the release APK is built unsigned.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) FileInputStream(keystorePropsFile).use { load(it) }
}
val hasSigning = keystorePropsFile.exists() && keystoreProps.getProperty("storeFile") != null

android {
    namespace = "net.localgateway"
    compileSdk = 34

    defaultConfig {
        applicationId = "net.localgateway"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.0.3"
        ndk {
            // Prebuilt Rust .so files live in src/main/jniLibs/<abi>/libsmsgateway.so
            // (produced by scripts/build-android.sh). arm64-v8a = real phones.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
        debug {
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
    testOptions {
        unitTests {
            // Robolectric (JVM tests only — never shipped in the APK) needs
            // Android resources to launch MainActivity and prove it opens.
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    // Intentionally empty for the app itself: only Android framework APIs so
    // the dependency tree stays trivially auditable (no AndroidX, no
    // analytics, no crash reporting — nothing that phones home).
    testImplementation("junit:junit:4.13.2")
    // Test-only: launches MainActivity on the JVM to guard against
    // launch crashes without needing a physical device.
    testImplementation("org.robolectric:robolectric:4.13")
}
