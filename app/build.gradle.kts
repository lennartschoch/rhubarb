plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "dev.jwise.rhubarb"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.jwise.rhubarb"
        minSdk = 28
        targetSdk = 37
        versionCode = 55
        versionName = "0.21.0"
        // Ship librexterm's symbol table inside the bundle so Play can name native frames.
        ndk { debugSymbolLevel = "SYMBOL_TABLE" }
    }
    // NDK used to build and strip librexterm.so (matches scripts/build-native.sh).
    ndkVersion = "29.0.14206865"

    val uploadStore = providers.gradleProperty("RHUBARB_UPLOAD_STORE_FILE").orNull
        ?.let { file(it.replaceFirst("~", System.getProperty("user.home"))) }
        ?.takeIf { it.exists() }
    val uploadPassword = providers.gradleProperty("RHUBARB_UPLOAD_PASSWORD").orNull

    signingConfigs {
        if (uploadStore != null && uploadPassword != null) {
            create("upload") {
                storeFile = uploadStore
                storePassword = uploadPassword
                keyAlias = providers.gradleProperty("RHUBARB_UPLOAD_KEY_ALIAS").orNull ?: "upload"
                keyPassword = providers.gradleProperty("RHUBARB_UPLOAD_KEY_PASSWORD").orNull ?: uploadPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources {
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }
    buildFeatures { compose = true; buildConfig = true }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    // M3 Expressive components (LoadingIndicator, MaterialShapes, ButtonGroup, toolbars…) ship in 1.5.
    implementation("androidx.compose.material3:material3:1.5.0-rc01")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-service:2.9.4")
    implementation("androidx.navigation:navigation-compose:2.9.5")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // Maintained SSH client + Bouncy Castle crypto (Ed25519, X25519, ML-KEM-768, ChaCha20-Poly1305)
    implementation("com.github.mwiede:jsch:2.28.9")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    // UnifiedPush connector for self-hosted ntfy / distributor push delivery
    implementation("org.unifiedpush.android:connector:3.3.6")

    // QR scanning for server addresses: ZXing, fully on-device (no Google Play services or analytics).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
}
