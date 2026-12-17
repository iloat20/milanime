// app 模块构建脚本
plugins {
    // AGP 9.x 内置 Kotlin 编译支持，无需再应用 kotlin-android 插件
    id("com.android.application")
    // Vitro 液态玻璃以 Compose Modifier 形式提供，需要 Compose 编译器
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.miniime"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.miniime"
        minSdk = 26
        targetSdk = 37
        versionCode = 65
        versionName = "0.9.23"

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

    buildFeatures {
        compose = true
    }
}

dependencies {
    // 仅用于设置页的 Vitro 液态玻璃预览（键盘本体仍为自绘 Canvas，见 README 说明）
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("io.github.itshedimisawi:vitro:0.1.0")
}