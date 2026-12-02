plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ea.sigilo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ea.sigilo"
        minSdk = 24
        targetSdk = 36
        versionCode = 14
        versionName = "0.4.8-alpha"
    }

    flavorDimensions += "rol"
    productFlavors {
        create("cliente") {
            dimension = "rol"
            applicationId = "com.ea.sigilo"
            buildConfigField("boolean", "ES_SERVIDOR", "false")
        }
        create("servidor") {
            dimension = "rol"
            applicationId = "com.ea.sigilo.servidor"
            buildConfigField("boolean", "ES_SERVIDOR", "true")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Extrae libsigilotsnet.so a nativeLibraryDir en Android 10–16 para ejecutar el cliente tsnet embebido.
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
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

// Marco nativo de Android + ZXing core (Java puro, sin AndroidX/Compose) para códigos QR de vinculación.
dependencies {
    implementation("com.google.zxing:core:3.5.3")
}
