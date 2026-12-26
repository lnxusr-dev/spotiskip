plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.avinas.spotiskip"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.avinas.spotiskip"
        // Personal build for an Android 11 (API 30) phone.
        minSdk = 30
        targetSdk = 30
        versionCode = 12
        versionName = "0.3.5"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = false
    }

    signingConfigs {
        create("release") {
            val ks = System.getenv("SPOTISKIP_STORE_FILE")
                ?: findProperty("SPOTISKIP_STORE_FILE") as String?
                ?: ""
            val ksp = System.getenv("SPOTISKIP_STORE_PASSWORD")
                ?: findProperty("SPOTISKIP_STORE_PASSWORD") as String?
                ?: ""
            val ka = System.getenv("SPOTISKIP_KEY_ALIAS")
                ?: findProperty("SPOTISKIP_KEY_ALIAS") as String?
                ?: ""
            val kp = System.getenv("SPOTISKIP_KEY_PASSWORD")
                ?: findProperty("SPOTISKIP_KEY_PASSWORD") as String?
                ?: ""
            if (ks.isNotBlank() && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = ksp
                keyAlias = ka
                keyPassword = kp
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSigning = signingConfigs.getByName("release")
            signingConfig = if (releaseSigning.storeFile != null) {
                releaseSigning
            } else {
                // Fallback for local sideload builds.
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/NOTICE.md",
                "META-INF/{AL2.0,LGPL2.1}",
                "META-INF/INDEX.LIST"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.flyfishxu:kadb:2.1.5")
    implementation("com.flyfishxu:kadb-mdns:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
