plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ru.avtoshield.vpn"
    compileSdk = 37

    defaultConfig {
        applicationId = "ru.avtoshield.vpn"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        minSdk = 29
        targetSdk = 34
        versionCode = 15
        versionName = "0.3.4-beta"

        // Only the build that GitHub offers can be replaced by the next one from there.
        buildConfigField("boolean", "UPDATES", "false")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
            if (providers.gradleProperty("previewApp").isPresent) {
                applicationIdSuffix = ".preview"
                manifestPlaceholders["appLabel"] = "Щит AI Тест"
            }
        }
        release {
            isMinifyEnabled = true
            // Personal build: installs next to the original, not debuggable so that Android can compile it.
            if (providers.gradleProperty("personalApp").isPresent) {
                applicationIdSuffix = ".plus"
                manifestPlaceholders["appLabel"] = "Щит AI"
                buildConfigField("boolean", "UPDATES", "true")
                signingConfig = signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { it.useJUnitPlatform() }
    }
}

dependencies {
    implementation(libs.zxing)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
