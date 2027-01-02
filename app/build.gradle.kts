import java.util.Properties

// app 模块构建脚本
plugins {
    // AGP 9.x 内置 Kotlin 编译支持，无需再应用 kotlin-android 插件
    id("com.android.application")
}

// release 签名：优先读环境变量，其次读仓库外/本地 keystore.properties（已 gitignore）。
// 当前发布密钥沿用可覆盖安装的既有证书；keystore 备份见项目目录 signing/，不得提交进仓库。
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun releaseSigningValue(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty(propName)?.takeIf { it.isNotBlank() }
val releaseStoreFile = releaseSigningValue("MILANIME_RELEASE_STORE_FILE", "storeFile")
val releaseStorePassword = releaseSigningValue("MILANIME_RELEASE_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = releaseSigningValue("MILANIME_RELEASE_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = releaseSigningValue("MILANIME_RELEASE_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword).all { !it.isNullOrBlank() }
// CI 可在没有发布密钥时显式产出未签名验证包；默认任何 release 构建缺少签名都直接失败，绝不静默回退 debug 签名。
val allowUnsignedRelease = (project.findProperty("allowUnsignedRelease") as String?)?.toBoolean() == true

val releaseArtifactRequested = gradle.startParameter.taskNames.any { raw ->
    val name = raw.substringAfterLast(':').lowercase()
    name == "assemblerelease" || name == "bundlerelease" || name == "build" || name == "assemble"
}
if (releaseArtifactRequested && !hasReleaseSigning && !allowUnsignedRelease) {
    throw GradleException(
        "缺少 release 签名配置：请提供 keystore.properties 或 MILANIME_RELEASE_* 环境变量；" +
            "仅 CI 验证包可显式传 -PallowUnsignedRelease=true。"
    )
}

android {
    namespace = "com.milanime"
    // Android 17 QPR2（SDK 37.2）：启用 RenderNode/View.setBackdropRenderEffect 原生 Backdrop API
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.milanime"
        minSdk = 26
        targetSdk = 37
        versionCode = 325
        versionName = "0.9.284"

        // v0.9.255 起多 ABI：arm64-v8a（真机主目标）/ armeabi-v7a（32 位旧设备）/ x86_64（模拟器）
        // 原生库以预编译 .so 随 jniLibs 打包（v0.9.134 起小 LLM 已移除，仅保留 libmilanime.so）；
        // 构建不调用 CMake，ndkVersion 仅用于 AGP strip 调试符号。
        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            // 0.9.24 起开启 R8 代码压缩与资源缩减；v0.9.123 起使用独立 release 签名配置。
            // 缺密钥时不再回退 debug 签名：发布构建 fail-fast；CI 验证包必须显式传 -PallowUnsignedRelease=true。
            // 诊断对照：-PnoMinify=true 时产出未混淆的 release 变体，用来一次性排除 R8 裁剪因素
            val noMinify = (project.findProperty("noMinify") as String?)?.toBoolean() == true
            isMinifyEnabled = !noMinify
            isShrinkResources = !noMinify
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // 只保留中文与英文，防止第三方库带入多余语言的翻译资源
        localeFilters.addAll(listOf("zh", "en"))
        // v0.9.266（P1-3/P2 体积）：仅把最常访问且压缩收益低的资产保持 APK 内未压缩供 Rust 直接 mmap；
        // nextword/contextlm/qwen gram 体积大且压缩收益高，改为首次落盘（约 24 MB，仍远小于旧版 60 MB），
        // 用精确文件名而非扩展名，避免 bigram/trigram/rerank 也被误压缩。
        noCompress += listOf("qj", "safetensors", "msime-bigram.bin", "msime-trigram.bin", "msime-rerank.bin")
    }

    packaging {
        // v0.9.110：原生库改回压缩打包（安装时由系统解压），APK 体积减少约 9 MB
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests {
            // Robolectric 平台矩阵测试需要 Android 资源与 manifest（仅测试期，不进入 APK）
            isIncludeAndroidResources = true
        }
    }

    lint {
        // 有意不支持 ChromeOS x86；已覆盖 arm64-v8a / armeabi-v7a / x86_64；
        // LiteRT 传递依赖里未被本 APK 打包的 x86_64 .so 存在 16KB 对齐提示，arm64 产物不受影响。
        disable += "ChromeOsAbiSupport"
        disable += "Aligned16KB"
    }

}

// 仓库瘦身（v0.9.266）后词典/模型与预编译 .so 不入 Git：新克隆或 CI 首次构建时自动补齐，
// 已有资产时任务直接跳过，不触碰本地已构建产物。
val ensureRepoAssets = tasks.register<Exec>("ensureRepoAssets") {
    group = "verification"
    description = "Restore gitignored dictionary/model assets and rebuild native libs when missing"
    workingDir = rootProject.projectDir
    val required = listOf(
        "src/main/assets/dict/msime-pinyin.qj",
        "src/main/assets/phono/manifest.json",
        "src/main/jniLibs/arm64-v8a/libmilanime.so",
        "src/main/jniLibs/armeabi-v7a/libmilanime.so",
        "src/main/jniLibs/x86_64/libmilanime.so",
        "src/main/jniLibs/arm64-v8a/libphono_core.so",
        "src/main/jniLibs/arm64-v8a/libmilanime_phono.so",
        "src/main/jniLibs/arm64-v8a/libc++_shared.so",
    )
    onlyIf { required.any { !file(it).exists() } }
    commandLine("bash", "scripts/bootstrap-assets.sh")
}

// 预编译 Rust 引擎归属校验：Rust 源码或 .so 与 stamp 不一致时阻止 release/单测构建，防止旧引擎随包。
val verifyRustNativeLib = tasks.register<Exec>("verifyRustNativeLib") {
    group = "verification"
    description = "Verify libmilanime.so matches current Rust source fingerprint"
    dependsOn(ensureRepoAssets)
    workingDir = rootProject.projectDir
    // Windows 不依赖 bash：使用同口径 Python 校验脚本，避免 WSL stub/安全策略拦截 preBuild。
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    if (isWindows) {
        commandLine("python3", "scripts/verify-rust-lib.py")
    } else {
        commandLine("bash", "scripts/verify-rust-lib.sh")
    }
}
tasks.named("preBuild") {
    dependsOn(ensureRepoAssets, verifyRustNativeLib)
}

dependencies {
    // 随 APK 内置的轻量级拼音纠错 Seq2Seq 模型（TFLite 运行时，完全离线）
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    // 仅单元测试期依赖：纯 JVM 验证候选规则/重排/已上屏记忆，不进入 APK
    testImplementation("junit:junit:4.13.2")
    // 仅单元测试期依赖：Robolectric 在 JVM 上跑 Android 26/34 平台矩阵，不进入 APK
    testImplementation("org.robolectric:robolectric:4.18.1")
}