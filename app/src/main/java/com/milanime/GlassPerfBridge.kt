package com.milanime

import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.concurrent.CopyOnWriteArrayList
import java.util.WeakHashMap

/**
 * 帧时间 → 降级档位的桥接层。
 *
 * - 帧耗时由既有 `FrameMetrics` 监听器喂入（见 ImeService.attachFrameMetrics），
 *   驱动纯逻辑 [GlassDegradePolicy]；
 * - 档位变化时在主线程通知监听方，把已挂玻璃的视图按缓存参数重放一遍；
 * - 视图用弱引用登记，视图销毁后不泄漏；不进入按键热路径，只在帧回调/档位切换时工作。
 */
internal object GlassPerfBridge {
    /** 一次 apply 调用缓存的参数，供降级/恢复后重放。 */
    data class ApplySpec(val radiusPx: Float, val saturation: Float)

    private val policy = GlassDegradePolicy()
    private val registered = WeakHashMap<View, ApplySpec>()
    private val levelListeners = CopyOnWriteArrayList<Runnable>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var level: GlassLevel = GlassLevel.NORMAL
        private set

    fun params(): GlassEffectParams = GlassEffectParams.forLevel(level)

    /** 喂入一帧总耗时（ms）；档位切换时通知监听方。 */
    @Synchronized
    fun recordFrame(frameMs: Double) {
        val newLevel = policy.recordFrame(frameMs)
        if (newLevel != level) {
            level = newLevel
            notifyChanged()
        }
    }

    @Synchronized
    fun register(view: View, spec: ApplySpec) {
        registered[view] = spec
    }

    @Synchronized
    fun unregister(view: View) {
        registered.remove(view)
    }

    /** 快照当前已登记的视图与参数（弱引用内容可能已被回收）。 */
    @Synchronized
    fun snapshot(): List<Pair<View, ApplySpec>> =
        registered.entries.map { it.key to it.value }

    fun addOnLevelChanged(listener: Runnable) {
        levelListeners.add(listener)
    }

    /** 注销档位监听（外观控制器销毁时调用，避免服务重建后监听堆积）。 */
    fun removeOnLevelChanged(listener: Runnable) {
        levelListeners.remove(listener)
    }

    /** 窗口隐藏时复位滞后计数，下次弹键盘从 NORMAL 重新评估。 */
    @Synchronized
    fun reset() {
        val changed = level != GlassLevel.NORMAL
        policy.reset()
        level = GlassLevel.NORMAL
        // 降级档复位后通知已登记视图回放 NORMAL 参数，避免旧档 RenderEffect 残留到下一次弹出
        if (changed) notifyChanged()
    }

    private fun notifyChanged() {
        for (listener in levelListeners) {
            try {
                mainHandler.post(listener)
            } catch (_: Throwable) {
            }
        }
    }
}
