# libmilanime_llm.so 预编译库来源说明

`app/src/main/jniLibs/arm64-v8a/libmilanime_llm.so` 是 v0.9.101 时由仓库内 `app/src/main/cpp/llama.cpp`（裁剪版 llama.cpp，MIT）与 `app/src/main/cpp/llm_jni.cpp`（JNI 绑定）通过 Android NDK 30.0.16248370 / CMake Release 构建、再由 Android Gradle 自动 strip 的 arm64-v8a 产物；v0.9.108 为统一应用标识，对二进制做等长字符串修补（仅重命名，不改逻辑与指令）。

- 大小：5,085,160 字节
- SHA-256（v0.9.108 重命名后）：`d9bb19480a7cc4a0edfbc413d7930fec87130219c14aa3d121c26b56b62b653c`
- 原始 v0.9.101 构建产物 SHA-256：`228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`（与 v0.9.101 APK 内库逐字节一致）。
- v0.9.108 二进制修补内容：将 `.dynstr` 中 3 个 LLM JNI 符号的包段统一为 `com_milanime`（导出名为 `Java_com_milanime_LlmNative_*`），SONAME → `libmilanime_llm.so`，按新符号名重算 `.gnu.hash` 的 3 条 chain，并将内部线程标识统一为 `milanime-llm`；所有替换均等长，未改任何函数体、导出行为或依赖。
- v0.9.102 按“删掉一半代码库但什么都不弄坏”的要求删除约 27 万行第三方 C/C++ 源码树，改为直接打包此预编译库；许可证见同目录 `llama.cpp-LICENSE` 与 `llama.cpp-licenses/`。
- 如需从源码重建：恢复 v0.9.101 的 `app/src/main/cpp/`，在 `app/build.gradle.kts` 中恢复 `externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }` 后执行 `:app:assembleRelease`。