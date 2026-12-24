plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

base {
    archivesName.set("AgentDroid-FixtureTarget")
}

android {
    namespace = "dev.agentdroid.fixturetarget"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.agentdroid.fixturetarget"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-fixture"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
