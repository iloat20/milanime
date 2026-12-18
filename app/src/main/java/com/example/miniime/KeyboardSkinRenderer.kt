package com.example.miniime

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 独立皮肤渲染链路：静态键面（底、文字、图标、阴影）在专用单线程 MiniIME-skin 上
 * 渲染成 ARGB_8888 Bitmap，主线程只做 drawBitmap 合成；按压/预览层仍走独立小层。
 * 两次请求之间若已有更新版本，旧任务直接丢弃（代际计数），避免主线程被旧皮肤回填。
 */
internal class KeyboardSkinRenderer(private val density: Float) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MiniIME-skin").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private val paints = KeyboardPaints() // 仅在皮肤线程访问
    @Volatile var renderedFrames: Long = 0L; private set
    @Volatile var droppedRequests: Long = 0L; private set
    @Volatile var lastRenderUs: Long = 0L; private set
    @Volatile var lastRenderThread: String = ""; private set

    fun request(
        width: Int, height: Int, keys: List<PlacedKey>, params: KeyboardSkinParams,
        onReady: (Bitmap) -> Unit
    ) {
        if (width <= 0 || height <= 0 || keys.isEmpty()) return
        val gen = generation.incrementAndGet()
        executor.execute {
            if (gen != generation.get()) {
                droppedRequests++
                return@execute
            }
            val t0 = SystemClock.elapsedRealtimeNanos()
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            drawKeyboardBase(Canvas(bmp), width.toFloat(), height.toFloat(), keys, params, density, paints)
            lastRenderUs = (SystemClock.elapsedRealtimeNanos() - t0) / 1000L
            lastRenderThread = Thread.currentThread().name
            renderedFrames++
            main.post {
                if (gen == generation.get()) onReady(bmp) else bmp.recycle()
            }
        }
    }

    fun close() {
        generation.incrementAndGet()
        executor.shutdownNow()
    }
}
