package com.example.miniime

import android.app.Application

/** 极简 Application：只安装本地崩溃日志钩子，不做任何网络/后台初始化。 */
class MiniImeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try { CrashJournal.install(this) } catch (_: Throwable) {}
    }
}
