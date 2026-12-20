// 根构建脚本：只声明插件版本，不在这里配置具体模块
plugins {
    // AGP 9.x 自带 Kotlin 编译支持（built-in Kotlin），不需要再单独应用 org.jetbrains.kotlin.android
    id("com.android.application") version "9.5.3" apply false
}
