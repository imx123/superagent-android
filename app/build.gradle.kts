plugins {
    id("com.android.application") version "9.1.1"
}

val acceptanceBuild = providers.gradleProperty("superagentAcceptance").orNull == "true"

android {
    namespace = "superagent.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "superagent.android"
        minSdk = 24
        targetSdk = 37
        versionCode = if (acceptanceBuild) 6 else 2
        versionName = "0.2.0-trial"
        buildConfigField("boolean", "PROTECT_SENSITIVE_WINDOWS", "true")
        manifestPlaceholders["showStandardLaunchers"] = "true"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        create("trial") {
            initWith(getByName("release"))
            applicationIdSuffix = ".trial"
            isDebuggable = false
            buildConfigField("boolean", "PROTECT_SENSITIVE_WINDOWS", "false")
            matchingFallbacks += listOf("release")
            manifestPlaceholders["showStandardLaunchers"] = "true"
            manifestPlaceholders["showAcceptanceLauncher"] = "false"
        }
        debug {
            buildConfigField("boolean", "PROTECT_SENSITIVE_WINDOWS", "false")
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
    // The persisted, unique, one shot work of a local reminder. The reminder falls back to
    // this work whenever the platform does not allow an exact alarm.
    implementation("androidx.work:work-runtime:2.11.2")
    testImplementation("junit:junit:4.13.2")
}
