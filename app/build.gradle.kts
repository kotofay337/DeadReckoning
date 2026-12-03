import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Локальные подписи — файл keystore.properties НЕ коммитим в git
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.example.deadreckoning"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.deadreckoning"
        minSdk = 26
        targetSdk = 36

        // Переопределяется через -PversionName=1.2.3 -PversionCode=42 при CI-сборке
        val vName = (project.findProperty("versionName") as String?) ?: "1.1"
        val vCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = vCode
        versionName = vName

        val maptilerKey = (project.findProperty("MAPTILER_KEY") as String?) ?: ""
        buildConfigField("String", "MAPTILER_KEY", "\"$maptilerKey\"")
    }

    signingConfigs {
        create("release") {
            val storePath = System.getenv("KEYSTORE_FILE")
                ?: keystoreProps.getProperty("storeFile")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                    ?: keystoreProps.getProperty("storePassword")
                keyAlias = System.getenv("KEY_ALIAS")
                    ?: keystoreProps.getProperty("keyAlias")
                keyPassword = System.getenv("KEY_PASSWORD")
                    ?: keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Применяем подпись только если keystore задан (иначе APK соберётся без подписи)
            val rel = signingConfigs.getByName("release")
            if (rel.storeFile != null) signingConfig = rel
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.maplibre.gl:android-sdk:11.5.2")
}
