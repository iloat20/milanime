# JNI 入口与 native 方法名由 Rust 侧按固定类名/方法名查找，不能被 R8 重命名或裁掉
-keep class com.example.miniime.NativeBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
