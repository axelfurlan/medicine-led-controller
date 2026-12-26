
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.medicinled.controller"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.medicinled.controller"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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
