# libmilaniem_llm.so 预编译库来源说明

`app/src/main/jniLibs/arm64-v8a/libmilaniem_llm.so` 是 v0.9.101 时由仓库内 `app/src/main/cpp/llama.cpp`（裁剪版 llama.cpp，MIT）与 `app/src/main/cpp/llm_jni.cpp`（JNI 绑定）通过 Android NDK 30.0.16248370 / CMake Release 构建、再由 Android Gradle 自动 strip 的 arm64-v8a 产物。

- 大小：5,085,160 字节
- SHA-256：`228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`
- 与 v0.9.101 APK 内 `lib/arm64-v8a/libmilaniem_llm.so` 逐字节一致（未改动任何 JNI 导出或行为）。
- v0.9.102 按“删掉一半代码库但什么都不弄坏”的要求删除约 27 万行第三方 C/C++ 源码树，改为直接打包此预编译库；许可证见同目录 `llama.cpp-LICENSE` 与 `llama.cpp-licenses/`。
- 如需从源码重建：恢复 v0.9.101 的 `app/src/main/cpp/`，在 `app/build.gradle.kts` 中恢复 `externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }` 后执行 `:app:assembleRelease`。