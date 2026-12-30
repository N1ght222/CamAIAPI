plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.camaiapi"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.camaiapi"
        minSdk = 27
        targetSdk = 35
        // номер сборки из ActionBuild: по нему приложение понимает, что вышло обновление
        versionCode = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    // библиотеки NPU должны распаковываться на диск, иначе Hexagon их не увидит
    packaging { jniLibs { useLegacyPackaging = true } }

    // постоянный ключ подписи, иначе новая версия не установится поверх старой
    signingConfigs {
        create("caa") {
            storeFile = file("caa.keystore")
            storePassword = "android"
            keyAlias = "caa"
            keyPassword = "android"
        }
    }

    buildTypes {
        // отладочная сборка считает фото в разы медленнее, поэтому отладку выключаем
        getByName("debug") {
            isDebuggable = false
            if (file("caa.keystore").exists()) signingConfig = signingConfigs.getByName("caa")
        }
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

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.29.0")
    implementation("com.qualcomm.qti:onnxruntime-android-qnn:2.8.0")
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
    implementation("com.qualcomm.qti:qnn-litert-delegate:2.52.0")
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
