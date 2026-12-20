// app 模块构建脚本
plugins {
    // AGP 9.x 内置 Kotlin 编译支持，无需再应用 kotlin-android 插件
    id("com.android.application")
}

android {
    namespace = "com.milanime"
    // Android 17 QPR2（SDK 37.2）：启用 RenderNode/View.setBackdropRenderEffect 原生 Backdrop API
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.milanime"
        minSdk = 26
        targetSdk = 37
        versionCode = 161
        versionName = "0.9.120"

        // 第一版只支持 arm64-v8a（AGP 9 新 DSL 中 abiFilters 放在 defaultConfig.ndk 下）
        // v0.9.102：原生库全部以预编译 .so 随 jniLibs 打包（libmilanime_llm.so 源码树已删除，
        // 构建不再调用 CMake，APK 内原生库与 v0.9.101 逐字节一致）；ndkVersion 仅用于 AGP strip 调试符号。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            // 0.9.24 起开启 R8 代码压缩与资源缩减，沿用 debug 签名以便覆盖安装已有版本
            // 诊断对照：-PnoMinify=true 时产出未混淆的 release 变体，用来一次性排除 R8 裁剪因素
            val noMinify = (project.findProperty("noMinify") as String?)?.toBoolean() == true
            isMinifyEnabled = !noMinify
            isShrinkResources = !noMinify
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

    androidResources {
        // 只保留中文与英文，防止第三方库带入多余语言的翻译资源
        localeFilters.addAll(listOf("zh", "en"))
    }

    packaging {
        // v0.9.110：原生库改回压缩打包（安装时由系统解压），APK 体积减少约 9 MB
        jniLibs {
            useLegacyPackaging = true
        }
    }

}

dependencies {
    // 随 APK 内置的轻量级拼音纠错 Seq2Seq 模型（TFLite 运行时，完全离线）
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    // 仅单元测试期依赖：纯 JVM 验证候选规则/重排/已上屏记忆，不进入 APK
    testImplementation("junit:junit:4.13.2")
}