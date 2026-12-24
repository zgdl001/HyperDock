package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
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
 * 「全部应用」独立卡片（V1.5.5）：
 *  - 图标尺寸（56dp）、圆角（14dp）、列间距（12dp）与总宽（352dp）与主界面 DockBarView 像素级一致；
 *  - 替换手写每帧衰减为系统原生 OverScroller + ViewConfiguration，彻底修复 120Hz 高刷屏轻滑冲底手感；
 *  - 搭配新版 IconBitmapCache 回调列表，杜绝滑动时图标丢失变文字占位。
 */
class AllAppsView(context: Context) : View(context) {

    interface Listener {
        fun onTap(app: RootController.RecentApp)
        fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float)
        fun onDragCancel()
    }

    var listener: Listener? = null
    /** 保留字段兼容旧接线；实际绘制统一走异步 IconBitmapCache。 */
    var iconLoader: ((String) -> Drawable?)? = null

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            invalidate()
        }

    /** 高度上限（小屏兜底：建议传 screenHeight * 0.75 - bottomBarAreaPx） */
    var maxHeightPx: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    var apps: List<RootController.RecentApp> = emptyList()
        set(value) {
            val same = field.size == value.size &&
                field.indices.all {
                    field[it].pkg == value[it].pkg &&
                        field[it].taskId == value[it].taskId &&
                        field[it].label == value[it].label
                }
            if (same) return
            field = value
            shortLabelCache.clear()
            scroller.abortAnimation()
            removeCallbacks(flingRunnable)
            offsetY = offsetY.coerceIn(0f, maxOffsetY())
            invalidate()
        }

    private val appCtx = context.applicationContext
    private val cols = 5
    private val targetVisibleRows = 7

    // 与 DockBarView 像素级对齐：pad(12)*2 + icon(56)*5 + gap(12)*4 = 352dp
    private val iconDp = 56f
    private val iconRadiusDp = 14f
    private val iconGapXDp = 12f
    private val padDp = 12f
    private val colPitchDp = iconDp + iconGapXDp // 68dp
    private val labelMaxWDp = 64f
    private val headerHDp = 28f
    private val rowHDp = 76f
    private val rowGapDp = 4f
    private val outerRadiusDp = iconRadiusDp + padDp // 26dp

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val clipPath = Path()

    private val fullRect = RectF()
    private val listClipRect = RectF()
    private val cellRect = RectF()
    private val iconRect = RectF()
    private val pressRect = RectF()

    private val shortLabelCache = HashMap<String, String>(128)
    private var invalidatePending = false
    private val invalidateRunnable = Runnable {
        invalidatePending = false
        invalidate()
    }
    private val onIconReady: () -> Unit = { scheduleInvalidate() }

    private enum class Mode { NONE, SCROLL_Y, DRAG }

    private val scroller = OverScroller(context)
    private val vc = ViewConfiguration.get(context)
    private val minFlingVel = vc.scaledMinimumFlingVelocity
    private val maxFlingVel = vc.scaledMaximumFlingVelocity
    private val slop = vc.scaledTouchSlop.toFloat().coerceAtLeast(dp(8f))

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

    private val longPressMs = 185L

    private val longPressRunnable = Runnable {
        if (mode == Mode.NONE && activeIndex in apps.indices) {
            mode = Mode.DRAG
            pressedIndex = -1
            invalidate()
            listener?.onDragStart(apps[activeIndex], lastRawX, lastRawY)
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
        isClickable = true
        isFocusable = false
    }

    fun resetScroll() {
        scroller.abortAnimation()
        removeCallbacks(flingRunnable)
        offsetY = 0f
        invalidate()
    }

    private fun scheduleInvalidate() {
        if (invalidatePending) return
        invalidatePending = true
        postOnAnimation(invalidateRunnable)
    }

    private fun totalRows(): Int =
        if (apps.isEmpty()) 1 else ceil(apps.size.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)

    private fun contentHeight(): Float {
        val rows = totalRows()
        return dp(4f) + dp(rowHDp) * rows + dp(rowGapDp) * (rows - 1) + dp(10f)
    }

    private fun viewportHeight(): Float = (height - dp(headerHDp)).coerceAtLeast(0f)

    private fun maxOffsetY(): Float = (contentHeight() - viewportHeight()).coerceAtLeast(0f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (dp(padDp) * 2 + dp(iconDp) * cols + dp(iconGapXDp) * (cols - 1)).roundToInt()
        val desiredH = (dp(headerHDp) + dp(4f) + dp(rowHDp) * targetVisibleRows +
            dp(rowGapDp) * (targetVisibleRows - 1) + dp(10f)).roundToInt()
        val h = if (maxHeightPx > 0) desiredH.coerceAtMost(maxHeightPx) else desiredH
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shortLabelCache.clear()
    }

    /** 单元格矩形居中对齐 DockBarView 同列图标中心，宽度 64dp 方便文字与点按命中。 */
    private fun fillSlotRect(idx: Int, out: RectF) {
        val col = idx % cols
        val row = idx / cols
        val iconCenterX = dp(padDp) + col * dp(colPitchDp) + dp(iconDp) / 2f
        val halfW = dp(labelMaxWDp) / 2f
        val y = dp(headerHDp) + dp(4f) + row * (dp(rowHDp) + dp(rowGapDp)) - offsetY
        out.set(iconCenterX - halfW, y, iconCenterX + halfW, y + dp(rowHDp))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = palette
        val w = width.toFloat()
        val h = height.toFloat()
        val outerR = dp(outerRadiusDp)
        fullRect.set(0f, 0f, w, h)

        bg.color = p.panelBg
        canvas.drawRoundRect(fullRect, outerR, outerR, bg)

        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(fullRect, outerR, outerR, Path.Direction.CW)
        canvas.clipPath(clipPath)
        bg.color = p.panelHighlight
        canvas.drawRect(0f, 0f, w, h * 0.25f, bg)
        canvas.restore()

        edge.color = p.panelStroke
        edge.strokeWidth = dp(1f)
        canvas.drawRoundRect(fullRect, outerR, outerR, edge)

        // 标题
        titlePaint.color = p.textSecondary
        titlePaint.textSize = sp(11.5f)
        val fmT = titlePaint.fontMetrics
        val ty = dp(headerHDp) / 2f - (fmT.ascent + fmT.descent) / 2f + dp(2f)
        canvas.drawText("全部应用 (${apps.size})", dp(padDp + 2f), ty, titlePaint)

        if (apps.isEmpty()) {
            labelPaint.color = p.textMuted
            labelPaint.textSize = sp(13f)
            canvas.drawText("正在加载应用列表…", w / 2f, h / 2f, labelPaint)
            return
        }

        val headerBottom = dp(headerHDp)
        val innerR = dp(iconRadiusDp)
        val iconSz = dp(iconDp)
        val slotTextMaxW = dp(labelMaxWDp)
        labelPaint.textSize = sp(10.5f)
        val fmL = labelPaint.fontMetrics

        val rowPitch = dp(rowHDp) + dp(rowGapDp)
        val firstRow = ((offsetY - dp(12f)) / rowPitch).toInt().coerceAtLeast(0)
        val lastRow = ((offsetY + (h - headerBottom) + dp(12f)) / rowPitch).toInt()
        val startIdx = (firstRow * cols).coerceIn(0, apps.size)
        val endIdx = ((lastRow + 1) * cols - 1).coerceAtMost(apps.lastIndex)

        canvas.save()
        listClipRect.set(dp(2f), headerBottom, w - dp(2f), h - dp(2f))
        val clipR = (outerR - dp(2f)).coerceAtLeast(0f)
        clipPath.reset()
        clipPath.addRoundRect(listClipRect, clipR, clipR, Path.Direction.CW)
        canvas.clipPath(clipPath)

        for (i in startIdx..endIdx) {
            fillSlotRect(i, cellRect)
            if (cellRect.bottom < headerBottom - dp(8f)) continue
            if (cellRect.top > h + dp(8f)) break

            val app = apps[i]
            val iconLeft = cellRect.centerX() - iconSz / 2f
            val iconTop = cellRect.top + dp(1f)
            iconRect.set(iconLeft, iconTop, iconLeft + iconSz, iconTop + iconSz)

            if (i == pressedIndex) {
                bg.color = p.pressedBg
                pressRect.set(
                    iconRect.left - dp(3f),
                    iconRect.top - dp(3f),
                    iconRect.right + dp(3f),
                    iconRect.bottom + dp(3f)
                )
                canvas.drawRoundRect(pressRect, innerR + dp(2f), innerR + dp(2f), bg)
            }

            val bmp = IconBitmapCache.get(app.pkg)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, iconRect, bmpPaint)
            } else {
                bg.color = p.iconFallbackBg
                canvas.drawRoundRect(iconRect, innerR, innerR, bg)
                labelPaint.color = p.textSecondary
                canvas.drawText(
                    app.label.take(1),
                    iconRect.centerX(),
                    iconRect.centerY() - (fmL.ascent + fmL.descent) / 2f,
                    labelPaint
                )
                IconBitmapCache.request(appCtx, app.pkg, app.icon, onIconReady)
            }

            labelPaint.color = p.textPrimary
            val shortLabel = shortLabelCache.getOrPut(app.pkg) {
                TextUtils.ellipsize(app.label, labelPaint, slotTextMaxW, TextUtils.TruncateAt.END).toString()
            }
            val ly = iconRect.bottom + dp(3f) - fmL.ascent
            canvas.drawText(shortLabel, cellRect.centerX(), ly, labelPaint)
        }

        canvas.restore()

        // 静默预取视口下方 2 行和上方 1 行（即使滚入视口，新版 IconBitmapCache 也会自动补挂 onIconReady）
        val prefetchStart = (startIdx - cols).coerceAtLeast(0)
        val prefetchEnd = (endIdx + cols * 2).coerceAtMost(apps.lastIndex)
        for (i in (endIdx + 1)..prefetchEnd) {
            val a = apps[i]
            if (IconBitmapCache.get(a.pkg) == null) {
                IconBitmapCache.request(appCtx, a.pkg, a.icon, null)
            }
        }
        for (i in prefetchStart until startIdx) {
            val a = apps[i]
            if (IconBitmapCache.get(a.pkg) == null) {
                IconBitmapCache.request(appCtx, a.pkg, a.icon, null)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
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
                if (activeIndex >= 0) postDelayed(longPressRunnable, longPressMs)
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
                    if (hypot(dx, dy) > slop * 0.7f) removeCallbacks(longPressRunnable)
                    if (abs(dy) > slop && abs(dy) >= abs(dx) && maxOffsetY() > 0f) {
                        mode = Mode.SCROLL_Y
                        // 重新锚定起点，避免起滑瞬间产生 10dp 跳变
                        downY = e.y
                        startOffsetY = offsetY
                        pressedIndex = -1
                        invalidate()
                    }
                }
                when (mode) {
                    Mode.SCROLL_Y -> {
                        offsetY = (startOffsetY - (e.y - downY)).coerceIn(0f, maxOffsetY())
                        invalidate()
                    }
                    Mode.DRAG -> listener?.onDragMove(e.rawX, e.rawY)
                    Mode.NONE -> Unit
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
                    Mode.NONE -> {
                        val idx = indexAt(e.x, e.y)
                        if (idx >= 0 && idx == activeIndex) {
                            performClick()
                            listener?.onTap(apps[idx])
                        }
                    }
                }
                resetTouch()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                val wasDrag = mode == Mode.DRAG
                resetTouch()
                if (wasDrag) listener?.onDragCancel()
                return true
            }
            else -> return super.onTouchEvent(e)
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun resetTouch() {
        mode = Mode.NONE
        activeIndex = -1
        pressedIndex = -1
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    private fun indexAt(x: Float, y: Float): Int {
        val headerBottom = dp(headerHDp)
        if (y < headerBottom || y > height || apps.isEmpty()) return -1
        val rowPitch = dp(rowHDp) + dp(rowGapDp)
        val colPitch = dp(colPitchDp)
        val row = ((y - headerBottom - dp(4f) + offsetY) / rowPitch).toInt()
        val col = ((x - dp(padDp) + dp(iconGapXDp) / 2f) / colPitch).toInt()
        if (row < 0 || col !in 0 until cols) return -1
        val idx = row * cols + col
        if (idx !in apps.indices) return -1
        fillSlotRect(idx, cellRect)
        return if (cellRect.contains(x, y)) idx else -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(invalidateRunnable)
        removeCallbacks(flingRunnable)
        scroller.abortAnimation()
        invalidatePending = false
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
