import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Подписи релиза — keystore.properties НЕ коммитим в git
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// local.properties — стандартное место для MAPTILER_KEY (обычно в .gitignore)
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Приоритет: env → local.properties → gradle.properties → ""
val envKey   = System.getenv("MAPTILER_KEY")
val localKey = localProps.getProperty("MAPTILER_KEY")
val propKey  = project.findProperty("MAPTILER_KEY") as String?

val resolvedMapTilerKey: String = envKey ?: localKey ?: propKey ?: ""

val keySource: String = when {
    envKey != null   -> "env"
    localKey != null -> "local.properties"
    propKey != null  -> "gradle.properties"
    else             -> "NONE"
}

android {
    namespace = "com.example.deadreckoning"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.deadreckoning"
        minSdk = 26
        targetSdk = 36

        val vName = (project.findProperty("versionName") as String?) ?: "1.1"
        val vCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = vCode
        versionName = vName

        val escaped = resolvedMapTilerKey
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "MAPTILER_KEY", "\"$escaped\"")
        buildConfigField("String", "DEBUG_KEYS_SOURCE", "\"$keySource\"")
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
