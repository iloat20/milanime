package com.milanime

import android.app.Application

/** 极简 Application：只安装本地崩溃日志钩子，不做任何网络/后台初始化。 */
class MilanimeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try { CrashJournal.install(this) } catch (_: Throwable) {}
        // 异步预热 AGSL 液态透镜着色器：解析源码 + 喂默认 uniform；内部全量 try/catch，
        // 失败不影响弹键盘，真正使用时仍有纯 blur 兜底路径。
        Thread {
            try { NativeBackdrop.prewarm() } catch (_: Throwable) {}
        }.start()
    }
}
