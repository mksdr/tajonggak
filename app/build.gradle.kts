import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

val releaseManifest = JsonSlurper().parseText(
    providers.fileContents(rootProject.layout.projectDirectory.file(".release-please-manifest.json")).asText.get(),
) as Map<*, *>
val appVersion = if (releaseManifest.isEmpty()) {
    val releaseConfig = JsonSlurper().parseText(
        providers.fileContents(rootProject.layout.projectDirectory.file("release-please-config.json")).asText.get(),
    ) as Map<*, *>
    releaseConfig["initial-version"] as? String ?: error("Release Please initial-version is missing")
} else {
    releaseManifest["."] as? String ?: error("The Release Please root package version is missing")
}

val versionParts = Regex("(0|[1-9][0-9]{0,3})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})")
    .matchEntire(appVersion)?.destructured ?: error("Invalid Android release version: $appVersion")
val (major, minor, patch) = versionParts
val appVersionCode = major.toLong() * 1_000_000 + minor.toLong() * 1_000 + patch.toLong()
require(appVersionCode in 1L..2_100_000_000L) { "Android versionCode out of range: $appVersionCode" }

room {
    schemaDirectory("$projectDir/schemas")
}

android {
    namespace = "com.mksdr.tajonggak"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.mksdr.tajonggak"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode.toInt()
        versionName = appVersion

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
