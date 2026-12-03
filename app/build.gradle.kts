plugins {
    id("com.android.application") version "8.10.1"
    id("org.jetbrains.kotlin.android") version "2.2.0"
}

val acceptanceBuild = providers.gradleProperty("superagentAcceptance").orNull == "true"

android {
    namespace = "superagent.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "superagent.android"
        minSdk = 24
        targetSdk = 36
        versionCode = if (acceptanceBuild) 5 else 1
        versionName = "0.1.0"
        manifestPlaceholders["showStandardLaunchers"] = "true"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (acceptanceBuild) ".acceptance" else ".debug"
            manifestPlaceholders["showStandardLaunchers"] = (!acceptanceBuild).toString()
            manifestPlaceholders["showAcceptanceLauncher"] = acceptanceBuild.toString()
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("cc.noharry:agent-runtime:0.5.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.sqlite:sqlite-bundled:2.6.0")
    testImplementation("junit:junit:4.13.2")
}
