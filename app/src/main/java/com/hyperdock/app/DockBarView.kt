package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Dock 弹层本体（V1.2）：自绘、不挂子 View。
 *
 * <p>V1.2 相比 V1.1 的减法与统一：
 * <ul>
 *   <li>取消顶部白色拉动横条、取消跟手展开/收回动画、取消横向滚动；</li>
 *   <li>固定每行 5 列（应用 + 末尾设置齿轮）：1~5 项显示 1 行，6~10 项显示 2 行，
 *       11 项及以上显示 3 行（最大 3 行）；超过 15 项时在 Dock 区域内上下滑动浏览；</li>
 *   <li>交互统一：轻点松手 = 全屏秒切；上下划（仅 >3 行时）= 纵向滚动；
 *       按住图标约 185ms = 进入拖拽（由 Service 接管预览层与落点判定）。</li>
 * </ul>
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

    var apps: List<RootController.RecentApp> = emptyList()
        set(value) {
            if (field.size == value.size &&
                field.indices.all { field[it].pkg == value[it].pkg && field[it].taskId == value[it].taskId }
            ) {
                return
            }
            field = value
            offsetY = 0f
            scrollVel = 0f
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
    private val gearIconDp = 28f

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    private val clipPath = Path()
    private val tmpRect = RectF()

    /** 齿轮图标（列表末尾设置入口） */
    private var gear: android.graphics.drawable.Drawable? = null

    // ---- 手势状态
    private enum class Mode { NONE, SCROLL_Y, DRAG }

    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startOffsetY = 0f
    private var offsetY = 0f
    private var scrollVel = 0f
    private var activeIndex = -1
    private var pressedIndex = -1
    private var pressedGear = false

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

    init {
        setClickable(true)
        setFocusable(false)
        try {
            gear = resources.getDrawable(R.drawable.ic_gear, null)
        } catch (_: Throwable) {
        }
    }

    fun resetScroll() {
        offsetY = 0f
        scrollVel = 0f
        invalidate()
    }

    // ---------------------------------------------------------------- 测量与几何

    private fun iconPx() = dp(iconDp)
    private fun gapPx() = dp(gapDp)
    private fun padPx() = dp(padDp)

    /** 总项数：全部最近应用 + 末尾 1 个设置齿轮（无应用时为 0） */
    private fun totalItems(): Int = if (apps.isEmpty()) 0 else apps.size + 1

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

    /** 第 idx 项（0..apps.size-1 为应用，apps.size 为设置齿轮）的绘制矩形 */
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

    private fun gearRect(): RectF = slotRectAt(apps.size)

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        val full = RectF(0f, 0f, w, h)
        val outerR = dp(outerRadiusDp).coerceAtMost(h / 2f)
        val innerR = dp(iconRadiusDp)

        // 毛玻璃底块：深色基底 + 顶部微亮高光
        bg.color = 0xF2141722.toInt()
        canvas.drawRoundRect(full, outerR, outerR, bg)

        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(full, outerR, outerR, Path.Direction.CW)
        canvas.clipPath(clipPath)
        bg.color = 0x0DFFFFFF
        canvas.drawRect(0f, 0f, w, h * 0.45f, bg)
        canvas.restore()

        edge.color = 0x1FFFFFFF
        edge.strokeWidth = dp(1f)
        canvas.drawRoundRect(full, outerR, outerR, edge)

        if (apps.isEmpty()) {
            text.color = 0x66FFFFFF
            text.textSize = dp(12f)
            canvas.drawText("暂无最近应用", w / 2f, h / 2f + dp(4f), text)
            return
        }

        // 内容区按当前外框内缩裁剪，纵向滚动时内容在卡片内平滑裁切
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
                bg.color = 0x2EFFFFFF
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
                bg.color = 0x33FFFFFF
                canvas.drawRoundRect(box, innerR, innerR, bg)
                text.color = 0xCCFFFFFF.toInt()
                text.textSize = dp(16f)
                val initial = apps[i].label.take(1)
                canvas.drawText(initial, box.centerX(), box.centerY() + dp(6f), text)
            }
        }

        drawGear(canvas, innerR, w, h)

        canvas.restore()
    }

    private fun drawGear(canvas: Canvas, innerR: Float, w: Float, h: Float) {
        val g = gear ?: return
        if (apps.isEmpty()) return
        val box = gearRect()
        if (box.right < -dp(8f) || box.left > w + dp(8f) ||
            box.bottom < -dp(8f) || box.top > h + dp(8f)
        ) return

        bg.color = if (pressedGear) 0x3DFFFFFF else 0x1EFFFFFF
        canvas.drawRoundRect(box, innerR, innerR, bg)

        val gSize = dp(gearIconDp)
        val gx = box.centerX() - gSize / 2f
        val gy = box.centerY() - gSize / 2f
        g.setBounds(gx.toInt(), gy.toInt(), (gx + gSize).toInt(), (gy + gSize).toInt())
        g.alpha = 0xE6
        g.draw(canvas)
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
                downX = e.x
                downY = e.y
                lastRawX = e.rawX
                lastRawY = e.rawY
                startOffsetY = offsetY
                scrollVel = 0f
                mode = Mode.NONE
                pressedGear = apps.isNotEmpty() && gearRect().contains(e.x, e.y)
                activeIndex = if (pressedGear) -1 else indexAt(e.x, e.y)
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
                        pressedGear = false
                        if (maxOffsetY() > 0f && ady >= adx) {
                            // 超过 3 行才允许纵向滚动；重新锚定起点避免跳变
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
                        velocity?.computeCurrentVelocity(1000)
                        val vy = velocity?.yVelocity ?: 0f
                        scrollVel = -vy * 0.14f
                        flingY()
                    }
                    Mode.DRAG -> listener?.onDragEnd(e.rawX, e.rawY)
                    else -> {
                        val idx = indexAt(e.x, e.y)
                        if (pressedGear && gearRect().contains(e.x, e.y)) {
                            listener?.onOpenSettings()
                        } else if (activeIndex >= 0 && idx == activeIndex &&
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
        pressedGear = false
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    /** 纵向惯性衰减（仅 >3 行时生效） */
    private fun flingY() {
        if (abs(scrollVel) < dp(20f)) {
            scrollVel = 0f
            return
        }
        postOnAnimation(object : Runnable {
            override fun run() {
                if (scrollVel == 0f || mode != Mode.NONE) return
                val max = maxOffsetY()
                if (max <= 0f) {
                    scrollVel = 0f
                    return
                }
                val next = (offsetY + scrollVel).coerceIn(0f, max)
                offsetY = next
                scrollVel *= 0.88f
                invalidate()
                if (abs(scrollVel) > dp(4f) && next > 0f && next < max) {
                    postOnAnimation(this)
                } else {
                    scrollVel = 0f
                }
            }
        })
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

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
