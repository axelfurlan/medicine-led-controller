
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun loadProperties(file: File) = Properties().apply { if (file.isFile) file.inputStream().use(::load) }

val appVersion = loadProperties(rootDir.resolve("version.properties"))

// Where the app looks for its own updates: app-update.properties (git-ignored, in the repo root). Without it the app
// is built with the update feature switched off. -PupdateConfig=<file> uses another file (for tests).
val updateConfig = loadProperties(file(findProperty("updateConfig") ?: rootDir.resolve("../app-update.properties")))

fun updateSetting(name: String, default: String = ""): String {
    val value = updateConfig.getProperty(name, default).trim()
    require(value.none { it == '"' || it == '\\' || it == '$' }) { "Invalid character in '$name' (app-update.properties)" }
    return "\"$value\""
}

android {
    namespace = "com.medicinled.controller"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.medicinled.controller"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersion.getProperty("versionCode").toInt()
        versionName = appVersion.getProperty("versionName")
        buildConfigField("String", "UPDATE_API", updateSetting("api", "https://api.github.com"))
        buildConfigField("String", "UPDATE_REPO", updateSetting("repo"))
        buildConfigField("String", "UPDATE_TOKEN", updateSetting("token"))
    }

    // Phones accept an update only if it is signed with the same key as the installed app, so every computer uses the
    // one kept in the private firmware repository (cloned beside this one) instead of its own ~/.android/debug.keystore.
    val sharedKeystore = rootDir.resolve("../../farmaci-firmware/config/debug.keystore")
    if (sharedKeystore.isFile) {
        signingConfigs.getByName("debug") { storeFile = sharedKeystore }
    } else {
        logger.warn("$sharedKeystore not found: the APK is signed with this computer's own debug key.")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }
}

// The medicine names shown in the app come from the configurator's configuration.json (git-ignored, in the repo
// root). When that file exists the APK uses it instead of the dummy src/main/assets copy ("Medicine 1", ...), so a
// build can never ship the placeholder names by mistake.
val realConfiguration = rootDir.resolve("../configuration.json")
if (realConfiguration.isFile) {
    val configurationAssets = layout.buildDirectory.dir("generated/configurationAssets").get().asFile
    realConfiguration.copyTo(configurationAssets.resolve("configuration.json"), overwrite = true)
    android.sourceSets.getByName("main").assets.setSrcDirs(listOf(configurationAssets))
} else {
    logger.warn("configuration.json not found in the repo root: the APK will show the dummy medicine names.")
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
}
