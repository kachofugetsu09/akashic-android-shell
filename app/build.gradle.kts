plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.akashic.shell"
    compileSdk = 36

        defaultConfig {
        applicationId = "com.akashic.shell"
        minSdk = 30
        targetSdk = 36
        versionCode = 31
        versionName = "0.10.0"
        // Only a personal sideload build may opt in on upgrade. Public APKs never opt users in.
        val ownerTrial = providers.gradleProperty("ownerInteractionTrial").orNull == "true"
        buildConfigField("boolean", "OWNER_INTERACTION_TRIAL", ownerTrial.toString())
        if (ownerTrial) versionNameSuffix = "-owner"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = providers.gradleProperty("testApplicationIdSuffix").getOrElse(".debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 演示版直接使用本机 debug 签名，便于侧载安装。
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += listOf("META-INF/**", "kotlin/**", "**/*.kotlin_builtins", "DebugProbesKt.bin")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
