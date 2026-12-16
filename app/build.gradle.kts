plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// CI passes the update channel ("stable" for tags, "preview" for main) and commit. Local builds are
// "local", which turns the in-app update check off: they aren't signed with the release key, so
// a published build can't install over them. appUpdateFeed overrides where releases are listed,
// for testing the update flow against a local server.
val appChannel: String = providers.gradleProperty("appChannel").getOrElse("local")
val appCommit: String = providers.gradleProperty("appCommit").getOrElse("")
val appUpdateFeed: String = providers.gradleProperty("appUpdateFeed")
    .getOrElse("https://api.github.com/repos/lockermanwxlf/mega-client/releases")

val megaSdkAbis: List<String> = providers.gradleProperty("megaSdk.abis")
    .getOrElse("armeabi-v7a arm64-v8a x86 x86_64").split(" ").filter(String::isNotBlank)

// Read from the SDK submodule so the version shown in the app always matches what was built.
val megaSdkVersion: String = rootProject.file("megasdk/include/mega/version.h").readText().let { header ->
    listOf("MAJOR", "MINOR", "MICRO").joinToString(".") { part ->
        Regex("#define MEGA_${part}_VERSION (\\d+)").find(header)!!.groupValues[1]
    }
}

android {
    namespace = "dev.megaclient"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.megaclient"
        minSdk = 28
        targetSdk = 36
        // CI passes these from the release tag; local builds use the defaults.
        versionCode = providers.gradleProperty("appVersionCode").map(String::toInt).getOrElse(1)
        versionName = providers.gradleProperty("appVersionName").getOrElse("0.1.0")
        buildConfigField("String", "MEGA_SDK_VERSION", "\"$megaSdkVersion\"")
        buildConfigField("String", "UPDATE_CHANNEL", "\"$appChannel\"")
        buildConfigField("String", "GIT_COMMIT", "\"$appCommit\"")
        buildConfigField("String", "UPDATE_FEED", "\"$appUpdateFeed\"")
        buildConfigField("boolean", "UPDATES_ENABLED", (appChannel != "local").toString())
    }

    // Release signing comes from the environment (the CI workflow decodes it from secrets).
    // Without it, release builds are signed with the debug key, which is fine locally but
    // can't be used to publish: Android refuses updates signed with a different key.
    val keystore = providers.environmentVariable("MEGA_CLIENT_KEYSTORE").orNull
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = providers.environmentVariable("MEGA_CLIENT_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("MEGA_CLIENT_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("MEGA_CLIENT_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            // R8 removes unused code (mostly Compose and its icon set); names are kept so
            // crash traces stay readable. See proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // One APK per CPU type (about a quarter of the size each), plus a universal one.
    splits {
        abi {
            isEnable = true
            reset()
            // Same ABIs as the SDK build, so no APK is made without libmega.so.
            include(*megaSdkAbis.toTypedArray())
            isUniversalApk = true
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        // Store libmega.so compressed (about 32 MB down to about 12 MB per ABI). Android
        // extracts it once at install instead of loading it straight from the APK.
        jniLibs.useLegacyPackaging = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":mega-sdk"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.navigation.suite)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.activity.compose)
    implementation(libs.fragment.ktx)
    implementation(libs.biometric)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.navigation.compose)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.coil.compose)
}
