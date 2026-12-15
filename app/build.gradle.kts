import java.util.Properties

plugins {
    id("com.android.application")

    id("kotlin-parcelize")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.21"
    alias(libs.plugins.kotlinCompose)
}
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Version is read from version.properties (gitignored, bumped by
// scripts/bin/android-release) so release bumps don't dirty the tracked
// build.gradle.kts.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}


android {
    namespace = "com.bnyro.clock"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.bnyro.clock"
        minSdk = 23
        targetSdk = 37
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }


        // Content hash of the app source, passed by scripts/bin/android-release
        // as -Papp.sourceHash. Baked into the APK so the release script can
        // verify the built APK matches the source it was invoked against
        // (see read_apk_source_hash). Defaults to "dev" for local builds.
        // Nothing personal is baked into the build: the sync server URL and
        // API token and the telemetry CouchDB credentials are entered once
        // in Settings and stored on the device (sync/SyncTokenStore.kt,
        // telemetry/TelemetryCredentials.kt).
        buildConfigField(
            "String",
            "SOURCE_HASH",
            "\"SRCHASH:" + providers.gradleProperty("app.sourceHash").getOrElse("dev") + "\""
        )
        // E2E builds (scripts/bin/android-e2e passes -Papp.e2e=true) never sync and tag
        // their telemetry device as e2e-clock. Keyed on this property, NOT BuildConfig.DEBUG:
        // android-release ships the debug variant for these apps, so DEBUG is true on the
        // phone too (that mistake killed phone sync + telemetry tagging for a night).
        buildConfigField("boolean", "E2E", providers.gradleProperty("app.e2e").getOrElse("false"))
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // The release script ships THIS variant for this app (the debug
            // build type carries the .debug applicationIdSuffix, so a debug
            // APK installs as a separate twin app - shipped as v31 by
            // mistake, 2026-11-15). Debug-signed so it installs with the
            // same key as the deployed build and android-release's
            // signature gate still applies.
            signingConfig = signingConfigs.getByName("debug")

        }
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {

    // Core And UI
    implementation(libs.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.navigation.compose)

    // Compose BOM
    implementation(platform(libs.compose.bom))
    implementation(libs.ui)
    implementation(libs.ui.graphics)
    implementation(libs.ui.tooling.preview)

    // Material Theme
    implementation(libs.material3)
    implementation(libs.material)
    implementation(libs.material.icons.extended)

    implementation(libs.sdp.android)
    implementation(libs.ui.viewbinding)
    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.ui.test.junit4)
    debugImplementation(libs.ui.tooling)
    debugImplementation(libs.ui.test.manifest)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Room DB
    ksp(libs.room.compiler)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)

    implementation(libs.kotlinx.serialization.json)

    // Sync with the clock sync API (see sync/ package)
    implementation(libs.work.runtime.ktx)
}
