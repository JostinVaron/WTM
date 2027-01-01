plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// La llave de firma vive fuera del repo: secretos de GitHub en CI.
val keystorePath: String? = System.getenv("WTM_KEYSTORE_FILE")

android {
    namespace = "app.wtm"
    compileSdk = 36

    defaultConfig {
        applicationId = "ai.ashna.wtmviewer"   // se conserva para actualizar sobre la app instalada
        minSdk = 29
        targetSdk = 36
        versionCode = 100
        versionName = "1.0.0"
    }

    signingConfigs {
        create("stable") {
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("WTM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("WTM_KEY_ALIAS")
                keyPassword = System.getenv("WTM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (keystorePath != null) "stable" else "debug")
        }
        // Igual que release, pero convive con la app instalada: para probar en equipos reales.
        create("lab") {
            initWith(getByName("release"))
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-lab"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf(
            "META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/versions/**", "META-INF/*.kotlin_module",
            "org/bouncycastle/x509/**", "org/bouncycastle/pqc/**", "DebugProbesKt.bin", "kotlin/**",
        )
    }
    androidResources { generateLocaleConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    lint { checkReleaseBuilds = true; abortOnError = true }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.animation)
    implementation(libs.activity.compose)
    implementation(libs.core)
    implementation(libs.lifecycle.compose)
    implementation(libs.coroutines)
    implementation(libs.kadb)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
