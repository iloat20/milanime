package com.example.miniime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View

/** 候选栏状态快照：Compose 侧用 snapshotFlow 推送给自绘 View，避免整栏 Compose 重绘。 */
internal data class CandidateBarSnapshot(
    val preedit: String,
    val candidates: List<String>,
    val expanded: Boolean,
    val inlineActive: Boolean,
    val glassMode: Boolean,
    val chineseMode: Boolean,
    val candTextSize: Float,
    val maxVisible: Int,
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val windowVisible: Boolean
)

/**
 * 候选栏差分绘制 View：
 * - 维护一张内容 Bitmap；候选变化时用 CandidateDiffPlanner 只 clear/重绘变化的候选槽位；
 * - 光标闪烁只 invalidate 光标小矩形，不重绘候选文字；
 * - 触摸用 GestureDetector 处理，避免与 Compose 指针层争抢。
 */
internal class CandidateBarDirtyView(context: Context) : View(context) {
    var onSelect: (Int) -> Unit = {}
    var onCandidateLongPress: (Int) -> Unit = {}
    var onExpandedChanged: (Boolean) -> Unit = {}
    var onToolbar: (Int) -> Unit = {}

    private val density = resources.displayMetrics.density
    private val layoutState = ComposeInputState()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val prePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevronPath = Path()
    private val toolBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val toolStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val toolFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val toolPath = Path()

    private var bitmap: Bitmap? = null
    private var bitmapCanvas: Canvas? = null
    private var snapshot: CandidateBarSnapshot? = null
    private var oldInputs: CandidateDiffPlanner.Inputs? = null
    private var currentSlots: List<CandidateUi.Slot> = emptyList()
    private data class CachedBarLayout(
        val slots: List<CandidateUi.Slot>,
        val visibleCount: Int,
        val topMode: Boolean,
        val divider: Boolean
    )
    private val layoutCache = CandidateLayoutCache<CachedBarLayout>()
    private var currentTopMode = false
    private var currentDivider = false
    private var currentIdle = true
    private var caretRect: CandidateDiffPlanner.Rect? = null
    private var caretOn = true
    private val handler = Handler(Looper.getMainLooper())
    private val caretBlink = object : Runnable {
        override fun run() {
            val hasPreedit = snapshot?.preedit?.isNotEmpty() == true && snapshot?.inlineActive != true
            if (!hasPreedit) return
            caretOn = !caretOn
            caretRect?.let { invalidateRect(it) }
            handler.postDelayed(this, 530L)
        }
    }

    // 供调试/回归统计：记录差分重绘次数与面积（不包含输入内容）
    var fullRedraws = 0; private set
    var dirtyRedraws = 0; private set
    var lastDirtyRects: List<CandidateDiffPlanner.Rect> = emptyList(); private set
    var fullAreaPx = 0f; private set
    var dirtyAreaPx = 0f; private set

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val hit = hitSlot(currentSlots, e.x, e.y, 12f * density, 8f * density) ?: return false
            when (hit.kind) {
                CandidateUi.KIND_SELECT -> onSelect(hit.index)
                CandidateUi.KIND_EXPAND -> onExpandedChanged(true)
                CandidateUi.KIND_COLLAPSE -> onExpandedChanged(false)
                CandidateUi.KIND_TOOL -> onToolbar(hit.index)
            }
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            val hit = hitSlot(currentSlots, e.x, e.y, 12f * density, 8f * density) ?: return
            if (hit.kind == CandidateUi.KIND_SELECT) onCandidateLongPress(hit.index)
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(caretBlink)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (bitmap == null || bitmap?.width != w || bitmap?.height != h)) {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmapCanvas = Canvas(bitmap!!)
            oldInputs = null
            snapshot?.let { update(it) }
        }
    }

    fun update(newSnapshot: CandidateBarSnapshot) {
        try {
            updateInternal(newSnapshot)
        } catch (_: Throwable) {
            // 缓存/差分绘制异常时清缓存重试一次，绝不让候选栏异常拖垮输入视图
            layoutCache.clear()
            oldInputs = null
            try { updateInternal(newSnapshot) } catch (_: Throwable) {}
        }
    }

    private fun updateInternal(newSnapshot: CandidateBarSnapshot) {
        snapshot = newSnapshot
        val w = if (width > 0) width else newSnapshot.widthPx
        val h = if (height > 0) height else newSnapshot.heightPx
        if (w <= 0 || h <= 0) return
        if (bitmap == null || bitmap!!.width != w || bitmap!!.height != h) {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmapCanvas = Canvas(bitmap!!)
            oldInputs = null
        }
        val old = snapshotBefore
        layoutState.preedit = newSnapshot.preedit
        layoutState.candidates = newSnapshot.candidates
        layoutState.expanded = newSnapshot.expanded
        layoutState.inlineActive = newSnapshot.inlineActive
        layoutState.glassMode = newSnapshot.glassMode
        layoutState.chineseMode = newSnapshot.chineseMode
        layoutState.candTextSize = newSnapshot.candTextSize
        layoutState.maxVisible = newSnapshot.maxVisible
        val wf = w.toFloat()
        val hf = h.toFloat()
        val idle = newSnapshot.preedit.isEmpty() && newSnapshot.candidates.isEmpty() && !newSnapshot.inlineActive
        // 槽位几何跨帧缓存：preedit 文本/光标闪烁不参与 key，命中时不重新 measureText
        val layout = layoutCache.getOrCompute(
            newSnapshot.candidates, idle, newSnapshot.inlineActive,
            wf, density, newSnapshot.candTextSize, newSnapshot.maxVisible
        ) {
            val computedSlots = if (newSnapshot.inlineActive) emptyList()
                else CandidateUi.collapsedSlots(layoutState, wf, density, paint)
            val visible = computedSlots.count { it.kind == CandidateUi.KIND_SELECT }
            val top = CandidateUi.usesTopChevron(
                newSnapshot.candidates, wf, density, newSnapshot.candTextSize, newSnapshot.maxVisible, paint
            )
            CachedBarLayout(computedSlots, visible, top, newSnapshot.candidates.size > visible && !top)
        }
        val slots = layout.slots
        currentSlots = slots
        val visibleCount = layout.visibleCount
        currentTopMode = layout.topMode
        currentDivider = layout.divider
        currentIdle = idle
        val plannerSlots = slots.map { s ->
            val text = when (s.kind) {
                CandidateUi.KIND_SELECT -> newSnapshot.candidates.getOrElse(s.index) { "" }
                CandidateUi.KIND_TOOL -> "tool${s.index}"
                CandidateUi.KIND_EXPAND -> "expand"
                else -> "collapse"
            }
            CandidateDiffPlanner.Slot("${s.kind}:${s.index}", CandidateDiffPlanner.Rect(s.left, s.top, s.right, s.bottom), text)
        }
        val inputs = CandidateDiffPlanner.Inputs(
            slots = plannerSlots,
            width = wf,
            height = hf,
            preedit = if (newSnapshot.inlineActive) "" else newSnapshot.preedit,
            idle = currentIdle,
            divider = currentDivider,
            glassMode = newSnapshot.glassMode,
            chineseMode = newSnapshot.chineseMode,
            density = density
        )
        val forceFull = old?.let { prev ->
            prev.preedit.isEmpty() != newSnapshot.preedit.isEmpty() ||
                (oldSnapshot?.candTextSize != newSnapshot.candTextSize) ||
                (oldSnapshot?.maxVisible != newSnapshot.maxVisible) ||
                (oldSnapshot?.expanded != newSnapshot.expanded) ||
                (oldSnapshot?.inlineActive != newSnapshot.inlineActive)
        } ?: true
        val plan = CandidateDiffPlanner.plan(old, inputs, forceFull)
        val c = bitmapCanvas ?: return
        if (plan.full) {
            c.drawColor(0, PorterDuff.Mode.CLEAR)
            drawContent(c, wf, hf, null)
            fullRedraws++
            fullAreaPx = wf * hf
        } else {
            lastDirtyRects = plan.rects
            for (r in plan.rects) {
                c.save()
                c.clipRect(r.left, r.top, r.right, r.bottom)
                c.drawColor(0, PorterDuff.Mode.CLEAR)
                drawContent(c, wf, hf, r)
                c.restore()
            }
            dirtyRedraws++
            dirtyAreaPx = plan.dirtyArea
        }
        if (plan.full) lastDirtyRects = listOf(CandidateDiffPlanner.Rect(0f, 0f, wf, hf))
        oldInputs = inputs
        oldSnapshot = newSnapshot
        // 光标区域独立更新
        val newCaret = computeCaretRect(wf, newSnapshot)
        val oldCaret = caretRect
        caretRect = newCaret
        if (oldCaret != newCaret) oldCaret?.let { invalidateRect(it.inflate(3f)) }
        if (plan.full) invalidate() else plan.rects.forEach { invalidateRect(it) }
        newCaret?.let { invalidateRect(it.inflate(3f)) }
        handler.removeCallbacks(caretBlink)
        caretOn = true
        if (newSnapshot.preedit.isNotEmpty() && newSnapshot.windowVisible) handler.postDelayed(caretBlink, 530L)
    }

    private val snapshotBefore: CandidateDiffPlanner.Inputs? get() = oldInputs
    private var oldSnapshot: CandidateBarSnapshot? = null

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap ?: return
        canvas.drawBitmap(bmp, 0f, 0f, null)
        if (!caretOn) return
        val cr = caretRect ?: return
        val s = snapshot ?: return
        if (s.inlineActive || s.preedit.isEmpty()) return
        caretPaint.color = if (s.glassMode) 0xFF2E6BD6.toInt() else 0xFF808080.toInt()
        canvas.drawRoundRect(cr.left, cr.top, cr.right, cr.bottom, 0.8f * density, 0.8f * density, caretPaint)
    }

    private fun invalidateRect(r: CandidateDiffPlanner.Rect) {
        invalidate(
            r.left.toInt().coerceAtLeast(0),
            r.top.toInt().coerceAtLeast(0),
            r.right.toInt().coerceAtMost(width.coerceAtLeast(0)),
            r.bottom.toInt().coerceAtMost(height.coerceAtLeast(0))
        )
    }

    private fun computeCaretRect(w: Float, s: CandidateBarSnapshot): CandidateDiffPlanner.Rect? {
        if (s.inlineActive || s.preedit.isEmpty()) return null
        prePaint.textSize = CandidateUi.PRE_TEXT_SP * density
        prePaint.textAlign = Paint.Align.LEFT
        val baseline = (CandidateUi.TOP_PAD_DP + 10.2f) * density
        val x = 18f * density
        val pw = prePaint.measureText(s.preedit)
        val caretX = (x + pw + 2f * density).coerceAtMost(w * 0.72f)
        val cy = baseline - 3.9f * density
        val half = 8f * density
        return CandidateDiffPlanner.Rect(caretX, cy - half, caretX + 1.5f * density, cy + half)
    }

    private fun drawContent(c: Canvas, w: Float, h: Float, only: CandidateDiffPlanner.Rect?) {
        val s = snapshot ?: return
        if (s.inlineActive) return
        val preBottom = (CandidateUi.TOP_PAD_DP + CandidateUi.PRE_H_DP) * density
        val preRect = CandidateDiffPlanner.Rect(0f, 0f, w * 0.78f, preBottom)
        if (s.preedit.isNotEmpty() && (only == null || only.intersects(preRect))) {
            prePaint.color = if (s.glassMode) 0xFF5E5E5E.toInt() else 0xFF9A9A9A.toInt()
            prePaint.textSize = CandidateUi.PRE_TEXT_SP * density
            prePaint.textAlign = Paint.Align.LEFT
            val baseline = (CandidateUi.TOP_PAD_DP + 10.2f) * density
            c.drawText(s.preedit, 18f * density, baseline, prePaint)
        }
        if (currentIdle) {
            if (only == null || only.top < h) drawIdleTools(c, w, s)
            return
        }
        if (s.candidates.isEmpty()) return
        val slots = currentSlots
        val visibleCount = slots.count { it.kind == CandidateUi.KIND_SELECT }
        if (currentDivider) {
            val dividerRight = CandidateDiffPlanner.Rect(w - 60f * density, 0f, w, h)
            if (only == null || only.intersects(dividerRight)) {
                dividerPaint.color = if (s.glassMode) 0x33000000 else 0x22FFFFFF
                dividerPaint.strokeWidth = 1f * density
                val dividerX = w - CandidateUi.DIVIDER_RIGHT_DP * density
                val rowCenter = (CandidateUi.TOP_PAD_DP + CandidateUi.PRE_H_DP + CandidateUi.ROW_H_DP / 2f) * density
                c.drawLine(dividerX, rowCenter - 10f * density, dividerX, rowCenter + 10f * density, dividerPaint)
            }
        }
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textPaint.textSize = s.candTextSize * density
        for (slot in slots) {
            val slotRect = CandidateDiffPlanner.Rect(slot.left, slot.top, slot.right, slot.bottom)
            if (only != null && !only.intersects(slotRect)) continue
            when (slot.kind) {
                CandidateUi.KIND_SELECT -> {
                    val first = slot.index == 0
                    val text = s.candidates.getOrElse(slot.index) { "" }
                    if (first && !s.glassMode) {
                        textPaint.textSize = s.candTextSize * density
                        val tw = textPaint.measureText(text)
                        val cw = maxOf(tw + 10f * density, 30f * density).coerceAtMost(slot.right - slot.left + 4f * density)
                        val ch = minOf(32f * density, slot.bottom - slot.top)
                        val cx = (slot.left + slot.right) / 2f
                        val cy = (slot.top + slot.bottom) / 2f
                        chipPaint.color = 0xFF2A2A2A.toInt()
                        c.drawRoundRect(cx - cw / 2f, cy - ch / 2f, cx + cw / 2f, cy + ch / 2f, 6f * density, 6f * density, chipPaint)
                    }
                    textPaint.color = when {
                        first && s.glassMode -> 0xFF1D5FBF.toInt()
                        first -> 0xFF78A8F5.toInt()
                        s.glassMode -> 0xFF151515.toInt()
                        else -> 0xFFE9E9E9.toInt()
                    }
                    textPaint.textSize = s.candTextSize * density
                    val baseline = (slot.top + slot.bottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                    c.drawText(text, (slot.left + slot.right) / 2f, baseline, textPaint)
                }
                CandidateUi.KIND_EXPAND -> {
                    chevronPaint.color = if (s.glassMode) 0xFF6E6E6E.toInt() else 0xFFB0B0B0.toInt()
                    chevronPaint.strokeWidth = 1.15f * density
                    val cx = (slot.left + slot.right) / 2f
                    val cy = (slot.top + slot.bottom) / 2f
                    chevronPath.reset()
                    chevronPath.moveTo(cx - 8f * density, cy - 4.5f * density)
                    chevronPath.lineTo(cx, cy + 4.5f * density)
                    chevronPath.lineTo(cx + 8f * density, cy - 4.5f * density)
                    c.drawPath(chevronPath, chevronPaint)
                }
                CandidateUi.KIND_COLLAPSE -> {
                    textPaint.color = if (s.glassMode) 0xFF1D5FBF.toInt() else 0xFF8FB4F0.toInt()
                    textPaint.textSize = CandidateUi.GRID_TEXT_SP * density
                    val baseline = (slot.top + slot.bottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                    c.drawText("收起", (slot.left + slot.right) / 2f, baseline, textPaint)
                }
            }
        }
    }

    private fun drawIdleTools(c: Canvas, w: Float, s: CandidateBarSnapshot) {
        val cy = CandidateUi.TOOL_CENTER_Y_DP * density
        val hideCx = w - CandidateUi.TOOL_EDGE_RIGHT_DP * density
        drawTool(c, CandidateUi.TOOL_SETTINGS, CandidateUi.TOOL_EDGE_LEFT_DP * density, cy, s)
        drawTool(c, CandidateUi.TOOL_CLIPBOARD, hideCx - CandidateUi.TOOL_GAP_CLIP_HIDE_DP * density, cy, s)
        drawTool(c, CandidateUi.TOOL_HIDE, hideCx, cy, s)
    }

    private fun drawTool(c: Canvas, icon: Int, cx: Float, cy: Float, s: CandidateBarSnapshot) {
        val r = CandidateUi.TOOL_RADIUS_DP * density
        toolBgPaint.color = if (s.glassMode) 0xD9FFFFFF.toInt() else 0xFF2A2A2A.toInt()
        c.drawCircle(cx, cy, r, toolBgPaint)
        toolStrokePaint.color = if (s.glassMode) 0xFF181818.toInt() else 0xFFDEDEDE.toInt()
        toolStrokePaint.strokeWidth = (if (s.glassMode) 2.2f else 1.55f) * density
        when (icon) {
            CandidateUi.TOOL_SETTINGS -> {
                val tw = 2.5f * density
                val th = 3.2f * density
                val dist = 6.9f * density
                toolFillPaint.color = toolStrokePaint.color
                for (i in 0 until 8) {
                    val a = i * Math.PI / 4.0
                    val px = cx + (dist * Math.sin(a)).toFloat()
                    val py = cy - (dist * Math.cos(a)).toFloat()
                    c.save()
                    c.rotate(i * 45f, px, py)
                    c.drawRoundRect(px - tw / 2f, py - th / 2f, px + tw / 2f, py + th / 2f, 1.1f * density, 1.1f * density, toolFillPaint)
                    c.restore()
                }
                c.drawCircle(cx, cy, 5.3f * density, toolStrokePaint)
                c.drawCircle(cx, cy, 1.9f * density, toolStrokePaint)
            }
            CandidateUi.TOOL_CLIPBOARD -> {
                val w = 11.2f * density
                val h = 14.6f * density
                val top = cy - h / 2f + 0.6f * density
                c.drawRoundRect(cx - w / 2f, top, cx + w / 2f, top + h, 2.2f * density, 2.2f * density, toolStrokePaint)
                c.drawRoundRect(cx - 2.6f * density, top - 1.35f * density, cx + 2.6f * density, top + 1.65f * density, 1.2f * density, 1.2f * density, toolStrokePaint)
                c.drawLine(cx - 2.4f * density, top + h * 0.5f, cx + 2.4f * density, top + h * 0.5f, toolStrokePaint)
                c.drawLine(cx - 2.4f * density, top + h * 0.72f, cx + 2.4f * density, top + h * 0.72f, toolStrokePaint)
            }
            CandidateUi.TOOL_HIDE -> {
                toolPath.reset()
                toolPath.moveTo(cx - 5.9f * density, cy - 3.1f * density)
                toolPath.lineTo(cx, cy + 3.1f * density)
                toolPath.lineTo(cx + 5.9f * density, cy - 3.1f * density)
                c.drawPath(toolPath, toolStrokePaint)
            }
        }
    }
}
