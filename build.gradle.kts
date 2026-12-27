import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application") version "8.10.1" apply false
    id("com.android.library") version "8.10.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.1.20" apply false
}

// The optional QA fixture and ordinary debug workflow stay unsplit.
configure(listOf(project(":server-app"), project(":tv-app"))) {
    pluginManager.withPlugin("com.android.application") {
        val localApks = providers.gradleProperty("naveloLocalApks").orNull == "true"
        extensions.configure<ApplicationExtension> {
            buildTypes.getByName("release") {
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
                // Only opt-in sideload builds use the certificate of existing installs.
                if (localApks) signingConfig = signingConfigs.getByName("debug")
            }
            if (localApks) {
                packaging.jniLibs.useLegacyPackaging = true
                splits.abi {
                    isEnable = true
                    reset()
                    include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
                    isUniversalApk = true
                }
            }
        }
    }
}
