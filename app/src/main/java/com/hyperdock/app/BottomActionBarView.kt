package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * 底部独立操作栏（对齐 5 列 Dock 宽 352dp × 高 48dp）：
 *   左正圆（全部应用） + 中胶囊（搜索应用） + 右正圆（设置齿轮）
 */
class BottomActionBarView(context: Context) : View(context) {

    interface Listener {
        fun onToggleAllApps()
        fun onOpenSearch()
        fun onOpenSettings()
    }

    var listener: Listener? = null

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            gear?.mutate()?.setTint(value.textPrimary)
            invalidate()
        }

    var allAppsActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var targetWidthPx: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    private enum class Btn { NONE, ALL, SEARCH, SETTINGS }

    private var pressed = Btn.NONE
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val tmp = RectF()
    private var gear: Drawable? = null

    private val leftRect = RectF()
    private val centerRect = RectF()
    private val rightRect = RectF()

    init {
        isClickable = true
        isFocusable = false
        gear = try {
            resources.getDrawable(R.drawable.ic_gear, null)?.mutate()
        } catch (_: Throwable) {
            null
        }
        gear?.setTint(palette.textPrimary)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = if (targetWidthPx > 0) targetWidthPx else dp(352f).roundToInt()
        val h = dp(48f).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val btn = h.toFloat()
        val gap = dp(12f)
        leftRect.set(0f, 0f, btn, btn)
        rightRect.set(w - btn, 0f, w.toFloat(), btn)
        centerRect.set(btn + gap, 0f, w - btn - gap, btn)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = palette
        val r = height / 2f
        val sw = dp(1f)
        stroke.strokeWidth = sw
        stroke.color = p.panelStroke

        // 左正圆：全部应用（始终先绘底色再叠加按压态，避免透明窗下发虚）
        bg.color = if (allAppsActive) p.accent else p.panelBg
        canvas.drawRoundRect(leftRect, r, r, bg)
        if (pressed == Btn.ALL) {
            bg.color = p.pressedBg
            canvas.drawRoundRect(leftRect, r, r, bg)
        }
        if (!allAppsActive) canvas.drawRoundRect(leftRect, r, r, stroke)
        drawGridIcon(
            canvas,
            leftRect.centerX(),
            leftRect.centerY(),
            if (allAppsActive) 0xFFFFFFFF.toInt() else p.textPrimary
        )

        // 中胶囊：搜索应用
        bg.color = p.panelBg
        canvas.drawRoundRect(centerRect, r, r, bg)
        if (pressed == Btn.SEARCH) {
            bg.color = p.pressedBg
            canvas.drawRoundRect(centerRect, r, r, bg)
        }
        canvas.drawRoundRect(centerRect, r, r, stroke)
        drawSearchContent(canvas, centerRect, p)

        // 右正圆：设置
        bg.color = p.panelBg
        canvas.drawRoundRect(rightRect, r, r, bg)
        if (pressed == Btn.SETTINGS) {
            bg.color = p.pressedBg
            canvas.drawRoundRect(rightRect, r, r, bg)
        }
        canvas.drawRoundRect(rightRect, r, r, stroke)
        gear?.let { g ->
            val gs = dp(22f).roundToInt()
            val gx = (rightRect.centerX() - gs / 2f).roundToInt()
            val gy = (rightRect.centerY() - gs / 2f).roundToInt()
            g.setBounds(gx, gy, gx + gs, gy + gs)
            g.draw(canvas)
        }
    }

    private fun drawGridIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        val sq = dp(6.5f)
        val gap = dp(3f)
        val half = sq + gap / 2f
        val cr = dp(2f)
        bg.color = color
        tmp.set(cx - half, cy - half, cx - gap / 2f, cy - gap / 2f)
        canvas.drawRoundRect(tmp, cr, cr, bg)
        tmp.set(cx + gap / 2f, cy - half, cx + half, cy - gap / 2f)
        canvas.drawRoundRect(tmp, cr, cr, bg)
        tmp.set(cx - half, cy + gap / 2f, cx - gap / 2f, cy + half)
        canvas.drawRoundRect(tmp, cr, cr, bg)
        tmp.set(cx + gap / 2f, cy + gap / 2f, cx + half, cy + half)
        canvas.drawRoundRect(tmp, cr, cr, bg)
    }

    private fun drawSearchContent(canvas: Canvas, rect: RectF, p: DockTheme.Palette) {
        val label = "搜索应用"
        textPaint.textSize = sp(14f)
        textPaint.color = p.textSecondary
        val tw = textPaint.measureText(label)
        val iconW = dp(16f)
        val gap = dp(8f)
        val total = iconW + gap + tw
        val startX = rect.centerX() - total / 2f
        val cy = rect.centerY()

        val mr = dp(5.5f)
        val mcx = startX + mr + dp(1f)
        val mcy = cy - dp(1f)
        iconPaint.color = p.textSecondary
        iconPaint.strokeWidth = dp(1.8f)
        canvas.drawCircle(mcx, mcy, mr, iconPaint)
        canvas.drawLine(
            mcx + mr * 0.72f, mcy + mr * 0.72f,
            mcx + mr * 0.72f + dp(4.5f), mcy + mr * 0.72f + dp(4.5f),
            iconPaint
        )

        val fm = textPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, startX + iconW + gap, textY, textPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = hit(e.x)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val now = hit(e.x)
                if (now != pressed) {
                    pressed = now
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val target = hit(e.x)
                val fire = target != Btn.NONE && target == pressed
                pressed = Btn.NONE
                invalidate()
                if (fire) {
                    performClick()
                    when (target) {
                        Btn.ALL -> listener?.onToggleAllApps()
                        Btn.SEARCH -> listener?.onOpenSearch()
                        Btn.SETTINGS -> listener?.onOpenSettings()
                        Btn.NONE -> Unit
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = Btn.NONE
                invalidate()
                return true
            }
            else -> return super.onTouchEvent(e)
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun hit(x: Float): Btn {
        val gapHalf = dp(6f)
        return when {
            x <= leftRect.right + gapHalf -> Btn.ALL
            x >= rightRect.left - gapHalf -> Btn.SETTINGS
            else -> Btn.SEARCH
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
