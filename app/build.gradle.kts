import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.privateplanner"
    compileSdk = 35
    testBuildType = "instrumentedTest"

    val releaseStoreFile = providers.environmentVariable("DAYTILE_RELEASE_STORE_FILE").orNull
    val releaseStorePassword = providers.environmentVariable("DAYTILE_RELEASE_STORE_PASSWORD").orNull
    val releaseKeyAlias = providers.environmentVariable("DAYTILE_RELEASE_KEY_ALIAS").orNull
    val releaseKeyPassword = providers.environmentVariable("DAYTILE_RELEASE_KEY_PASSWORD").orNull

    defaultConfig {
        applicationId = "com.privateplanner"
        minSdk = 26
        targetSdk = 35
        versionCode = 18
        versionName = "1.6.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resourceConfigurations += setOf("en")
    }

    signingConfigs {
        if (
            !releaseStoreFile.isNullOrBlank() &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        create("instrumentedTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".instrumented"
            matchingFallbacks += "debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles("proguard-rules.pro")
            vcsInfo.include = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        noCompress += "flac"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        dex {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "kotlin/**",
                "kotlin-tooling-metadata.json"
            )
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.runner:1.7.0")
}
