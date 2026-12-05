import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firma con el certificado del proyecto (sigilo-release.jks). Las credenciales viven en
// keystore.properties, que está en .gitignore; el almacén también. Si el archivo no existe
// (por ejemplo, en otra copia del repo), se compila sin firma propia y Gradle usa la de debug.
val propiedadesFirma = Properties().apply {
    val archivo = rootProject.file("keystore.properties")
    if (archivo.exists()) archivo.inputStream().use { load(it) }
}
val hayFirma = propiedadesFirma.getProperty("storeFile") != null

android {
    namespace = "com.ea.sigilo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ea.sigilo"
        minSdk = 24
        targetSdk = 36
        versionCode = 33
        versionName = "1.0.2"
    }

    signingConfigs {
        if (hayFirma) {
            create("sigilo") {
                storeFile = rootProject.file(propiedadesFirma.getProperty("storeFile"))
                storePassword = propiedadesFirma.getProperty("storePassword")
                keyAlias = propiedadesFirma.getProperty("keyAlias")
                keyPassword = propiedadesFirma.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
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
            if (hayFirma) signingConfig = signingConfigs.getByName("sigilo")
        }
        debug {
            // El APK de depuración sale también con el certificado del proyecto, para que
            // las pruebas se instalen encima de la versión publicada sin desinstalar.
            if (hayFirma) signingConfig = signingConfigs.getByName("sigilo")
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
