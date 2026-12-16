// app 模块构建脚本
plugins {
    // AGP 9.x 内置 Kotlin 编译支持，无需再应用 kotlin-android 插件
    id("com.android.application")
}

android {
    namespace = "com.example.miniime"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.miniime"
        minSdk = 26
        targetSdk = 37
        versionCode = 22
        versionName = "0.7.0"

        // 第一版只支持 arm64-v8a（AGP 9 新 DSL 中 abiFilters 放在 defaultConfig.ndk 下）
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            // 第一版不做混淆，方便排查；后续阶段再按体积需要开启
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}