package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Dock 弹层本体（V1.5.5）：自绘、不挂子 View。
 * - 固定每行 5 列（56dp 图标、14dp 圆角、12dp 间距与内边距，总宽 352dp）；
 * - 超过 15 项时使用原生 OverScroller 做帧率无关的物理惯性滚动（修复 120Hz 下轻滑冲底问题）。
 */
class DockBarView(context: Context) : View(context) {

    interface Listener {
        fun onTap(app: RootController.RecentApp)
        fun onDismiss()
        fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float)
        fun onDragCancel()
        fun onOpenSettings()
    }

    var listener: Listener? = null

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            invalidate()
        }

    var apps: List<RootController.RecentApp> = emptyList()
        set(value) {
            if (field.size == value.size &&
                field.indices.all { field[it].pkg == value[it].pkg && field[it].taskId == value[it].taskId }
            ) {
                return
            }
            field = value
            scroller.abortAnimation()
            removeCallbacks(flingRunnable)
            offsetY = 0f
            requestLayout()
            invalidate()
        }

    // ---- 尺寸（dp）：每行固定 5 列，等距 + 同心圆角
    private val iconDp = 56f
    private val iconRadiusDp = 14f
    private val gapDp = 12f
    private val padDp = 12f
    private val outerRadiusDp = iconRadiusDp + padDp
    private val visibleCols = 5
    private val maxVisibleRows = 3

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    private val clipPath = Path()
    private val tmpRect = RectF()

    // ---- 手势与原生滚动物理
    private enum class Mode { NONE, SCROLL_Y, DRAG }

    private val scroller = OverScroller(context)
    private val vc = ViewConfiguration.get(context)
    private val minFlingVel = vc.scaledMinimumFlingVelocity
    private val maxFlingVel = vc.scaledMaximumFlingVelocity

    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startOffsetY = 0f
    private var offsetY = 0f
    private var activeIndex = -1
    private var pressedIndex = -1

    private var velocity: VelocityTracker? = null

    private val slop = 18f * resources.displayMetrics.density
    private val longPressMs = 185L

    private val longPressRunnable = Runnable {
        if (mode == Mode.NONE && activeIndex in apps.indices) {
            val idx = activeIndex
            mode = Mode.DRAG
            pressedIndex = idx
            invalidate()
            listener?.onDragStart(apps[idx], lastRawX, lastRawY)
        }
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (mode != Mode.NONE) {
                scroller.abortAnimation()
                return
            }
            if (scroller.computeScrollOffset()) {
                val max = maxOffsetY()
                offsetY = scroller.currY.toFloat().coerceIn(0f, max)
                invalidate()
                if (!scroller.isFinished) {
                    postOnAnimation(this)
                }
            }
        }
    }

    init {
        setClickable(true)
        setFocusable(false)
    }

    fun resetScroll() {
        scroller.abortAnimation()
        removeCallbacks(flingRunnable)
        offsetY = 0f
        invalidate()
    }

    // ---------------------------------------------------------------- 测量与几何

    private fun iconPx() = dp(iconDp)
    private fun gapPx() = dp(gapDp)
    private fun padPx() = dp(padDp)

    /** 总项数：全部最近应用（设置齿轮已移到独立的 BottomActionBarView） */
    private fun totalItems(): Int = apps.size

    private fun totalRows(): Int {
        val total = totalItems()
        if (total <= 0) return 1
        return ceil(total.toDouble() / visibleCols.toDouble()).toInt().coerceAtLeast(1)
    }

    private fun visibleRows(): Int = totalRows().coerceIn(1, maxVisibleRows)

    private fun heightForRows(rows: Int): Float =
        padPx() * 2 + iconPx() * rows + gapPx() * (rows - 1)

    private fun contentHeight(): Float {
        val rows = totalRows()
        return padPx() * 2 + iconPx() * rows + gapPx() * (rows - 1)
    }

    private fun viewportHeight(): Float = height.toFloat()

    private fun maxOffsetY(): Float =
        if (totalRows() <= maxVisibleRows || height <= 0) 0f
        else (contentHeight() - viewportHeight()).coerceAtLeast(0f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val total = totalItems()
        val cols = if (total <= 0) 3 else total.coerceAtMost(visibleCols)
        val rows = visibleRows()
        val w = padPx() * 2 + iconPx() * cols + gapPx() * (cols - 1)
        val h = heightForRows(rows)
        setMeasuredDimension(w.toInt(), h.toInt())
    }

    /** 第 idx 项的绘制矩形 */
    private fun slotRectAt(idx: Int): RectF {
        val icon = iconPx()
        val gap = gapPx()
        val pad = padPx()
        val col = idx % visibleCols
        val row = idx / visibleCols
        val x = pad + col * (icon + gap)
        val y = pad + row * (icon + gap) - offsetY
        return RectF(x, y, x + icon, y + icon)
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        val full = RectF(0f, 0f, w, h)
        val outerR = dp(outerRadiusDp).coerceAtMost(h / 2f)
        val innerR = dp(iconRadiusDp)
        val p = palette

        bg.color = p.panelBg
        canvas.drawRoundRect(full, outerR, outerR, bg)

        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(full, outerR, outerR, Path.Direction.CW)
        canvas.clipPath(clipPath)
        bg.color = p.panelHighlight
        canvas.drawRect(0f, 0f, w, h * 0.45f, bg)
        canvas.restore()

        edge.color = p.panelStroke
        edge.strokeWidth = dp(1f)
        canvas.drawRoundRect(full, outerR, outerR, edge)

        if (apps.isEmpty()) {
            text.color = p.textMuted
            text.textSize = dp(12f)
            canvas.drawText("暂无最近应用", w / 2f, h / 2f + dp(4f), text)
            return
        }

        canvas.save()
        clipPath.reset()
        val clipPad = dp(2f)
        clipPath.addRoundRect(
            RectF(clipPad, clipPad, w - clipPad, h - clipPad),
            (outerR - clipPad).coerceAtLeast(0f), (outerR - clipPad).coerceAtLeast(0f),
            Path.Direction.CW
        )
        canvas.clipPath(clipPath)

        for (i in apps.indices) {
            val box = slotRectAt(i)
            if (box.right < -dp(8f) || box.left > w + dp(8f) ||
                box.bottom < -dp(8f) || box.top > h + dp(8f)
            ) continue

            if (i == pressedIndex) {
                bg.color = p.pressedBg
                tmpRect.set(box.left - dp(3f), box.top - dp(3f), box.right + dp(3f), box.bottom + dp(3f))
                canvas.drawRoundRect(tmpRect, innerR + dp(2f), innerR + dp(2f), bg)
            }

            val icon = apps[i].icon
            if (icon != null) {
                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(box, innerR, innerR, Path.Direction.CW)
                canvas.clipPath(clipPath)
                icon.setBounds(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
                icon.draw(canvas)
                canvas.restore()
            } else {
                bg.color = p.iconFallbackBg
                canvas.drawRoundRect(box, innerR, innerR, bg)
                text.color = p.textPrimary
                text.textSize = dp(16f)
                val initial = apps[i].label.take(1)
                canvas.drawText(initial, box.centerX(), box.centerY() + dp(6f), text)
            }
        }

        canvas.restore()
    }

    // ---------------------------------------------------------------- 触摸

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                listener?.onDismiss()
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressRunnable)
                removeCallbacks(flingRunnable)
                if (!scroller.isFinished) scroller.abortAnimation()
                downX = e.x
                downY = e.y
                lastRawX = e.rawX
                lastRawY = e.rawY
                startOffsetY = offsetY
                mode = Mode.NONE
                activeIndex = indexAt(e.x, e.y)
                pressedIndex = activeIndex
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                if (activeIndex in apps.indices) {
                    postDelayed(longPressRunnable, longPressMs)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                lastRawX = e.rawX
                lastRawY = e.rawY
                val dx = e.x - downX
                val dy = e.y - downY

                if (mode == Mode.NONE) {
                    val adx = abs(dx)
                    val ady = abs(dy)
                    if (hypot(dx, dy) > slop * 0.6f) {
                        removeCallbacks(longPressRunnable)
                    }
                    if (hypot(dx, dy) > slop) {
                        pressedIndex = -1
                        if (maxOffsetY() > 0f && ady >= adx) {
                            mode = Mode.SCROLL_Y
                            downY = e.y
                            startOffsetY = offsetY
                            invalidate()
                        }
                    }
                }

                when (mode) {
                    Mode.SCROLL_Y -> {
                        offsetY = (startOffsetY - (e.y - downY)).coerceIn(0f, maxOffsetY())
                        invalidate()
                    }
                    Mode.DRAG -> listener?.onDragMove(e.rawX, e.rawY)
                    else -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                velocity?.addMovement(e)
                when (mode) {
                    Mode.SCROLL_Y -> {
                        velocity?.computeCurrentVelocity(1000, maxFlingVel.toFloat())
                        val vy = (velocity?.yVelocity ?: 0f).roundToInt()
                        val max = maxOffsetY().roundToInt()
                        if (max > 0 && abs(vy) >= minFlingVel) {
                            scroller.fling(0, offsetY.roundToInt(), 0, -vy, 0, 0, 0, max)
                            postOnAnimation(flingRunnable)
                        }
                    }
                    Mode.DRAG -> listener?.onDragEnd(e.rawX, e.rawY)
                    else -> {
                        val idx = indexAt(e.x, e.y)
                        if (activeIndex >= 0 && idx == activeIndex &&
                            hypot(e.x - downX, e.y - downY) <= slop * 2.5f
                        ) {
                            listener?.onTap(apps[activeIndex])
                        } else {
                            listener?.onDismiss()
                        }
                    }
                }
                resetPress()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                val wasDrag = mode == Mode.DRAG
                mode = Mode.NONE
                resetPress()
                if (wasDrag) listener?.onDragCancel()
                return true
            }

            else -> return super.onTouchEvent(e)
        }
    }

    private fun resetPress() {
        mode = Mode.NONE
        activeIndex = -1
        pressedIndex = -1
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    private fun indexAt(x: Float, y: Float): Int {
        if (apps.isEmpty()) return -1
        for (i in apps.indices) {
            val b = slotRectAt(i)
            if (x >= b.left - dp(2f) && x <= b.right + dp(2f) &&
                y >= b.top - dp(2f) && y <= b.bottom + dp(2f)
            ) return i
        }
        return -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(flingRunnable)
        scroller.abortAnimation()
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
