// app 模块构建脚本
plugins {
    // AGP 9.x 内置 Kotlin 编译支持，无需再应用 kotlin-android 插件
    id("com.android.application")
    // Vitro 液态玻璃以 Compose Modifier 形式提供，需要 Compose 编译器
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.miniime"
    // Android 17 QPR2（SDK 37.2）：启用 RenderNode/View.setBackdropRenderEffect 原生 Backdrop API
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.example.miniime"
        minSdk = 26
        targetSdk = 37
        versionCode = 119
        versionName = "0.9.78"

        // 第一版只支持 arm64-v8a（AGP 9 新 DSL 中 abiFilters 放在 defaultConfig.ndk 下）
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release")
                cppFlags += "-O3"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            // 0.9.24 起开启 R8 代码压缩与资源缩减，沿用 debug 签名以便覆盖安装已有版本
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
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
    // 随 APK 内置的轻量级拼音纠错 Seq2Seq 模型（TFLite 运行时，完全离线）
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    // 仅单元测试期依赖：纯 JVM 验证候选规则/重排/已上屏记忆，不进入 APK
    testImplementation("junit:junit:4.13.2")
}