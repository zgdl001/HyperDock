package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.View

/**
 * 拖拽预览层（V1.2）：全屏、半透明、不拦截触摸（窗口带 FLAG_NOT_TOUCHABLE）。
 *
 * <p>三区 + 一块原 Dock 取消区：
 * <ul>
 *   <li>上区 0~35%：目标应用放入上半屏（原应用留下半屏）；</li>
 *   <li>中区 35~68%：目标开澎湃原生小窗；</li>
 *   <li>下区 68~100%：原应用留上半屏，目标应用放下半屏；</li>
 *   <li>手指落在原 Dock 卡片矩形 [dockBounds] 内：取消（此时上下中三区均不高亮）。</li>
 * </ul>
 */
class DragPreviewView(context: Context) : View(context) {

    enum class Zone { NONE, TOP_SPLIT, MINI, BOTTOM_SPLIT, CANCEL }

    var zone: Zone = Zone.NONE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 拖拽开始那一刻 Dock 卡片在屏幕上的真实矩形（屏幕坐标系） */
    var dockBounds: RectF = RectF()
        set(value) {
            field.set(value)
            invalidate()
        }

    /**
     * 取消区形态：false = NORMAL 态，拖回原 Dock 卡片矩形内取消；
     * true = ALL_APPS / SEARCH 大面板态，改用屏幕最底部 90~100% 全宽横条取消，
     * 避免大面板遮挡小窗和下半屏。
     */
    var cancelStrip: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 跟手的浮标 */
    var fingerX = 0f
        set(value) {
            field = value
            invalidate()
        }

    var fingerY = 0f
        set(value) {
            field = value
            invalidate()
        }

    var dragIcon: Drawable? = null

    var dragLabel: String = ""

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val path = Path()

    private val topEnd = 0.35f
    private val midEnd = 0.68f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (zone == Zone.NONE) return

        val h = height.toFloat()
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val ox = loc[0].toFloat()
        val oy = loc[1].toFloat()

        drawZone(canvas, 0f, h * topEnd, Zone.TOP_SPLIT, "松手：放入上半屏", false)
        drawZone(canvas, h * topEnd, h * midEnd, Zone.MINI, "松手：澎湃小窗", false)
        drawZone(canvas, h * midEnd, h, Zone.BOTTOM_SPLIT, "松手：放入下半屏", true)
        if (cancelStrip) drawCancelStrip(canvas) else drawCancelDock(canvas, ox, oy)

        drawFinger(canvas, ox, oy)
    }

    private fun drawZone(
        canvas: Canvas,
        top: Float,
        bottom: Float,
        z: Zone,
        text: String,
        labelNearTop: Boolean
    ) {
        val active = zone == z
        val inset = dp(16f)
        val rect = RectF(inset, top + inset, width - inset, bottom - inset)

        fill.color = if (active) 0x2E33B5FF else 0x0CFFFFFF
        canvas.drawRoundRect(rect, dp(24f), dp(24f), fill)
        stroke.color = if (active) 0xFF4FA8FF.toInt() else 0x1FFFFFFF
        stroke.strokeWidth = if (active) dp(2.5f) else dp(1.2f)
        canvas.drawRoundRect(rect, dp(24f), dp(24f), stroke)

        // 下区的标签靠近 68% 分界线放置，避开位于底部的 Dock 取消框
        val labelCy = if (labelNearTop) (rect.top + dp(24f)) else rect.centerY()
        drawPill(canvas, rect.centerX(), labelCy, text, active, 0xFF4FA8FF.toInt())
    }

    /** 原 Dock 位置的取消区：淡红虚线圆角框；即使 Dock 在底部 68~100% 内也与下区蓝色框区分开 */
    private fun drawCancelDock(canvas: Canvas, ox: Float, oy: Float) {
        if (dockBounds.isEmpty) return
        val active = zone == Zone.CANCEL
        val rect = RectF(
            dockBounds.left - ox - dp(2f),
            dockBounds.top - oy - dp(2f),
            dockBounds.right - ox + dp(2f),
            dockBounds.bottom - oy + dp(2f)
        )
        val r = dp(outerCancelRadius)
        fill.color = if (active) 0x33FF5A5A else 0x0AFF5A5A
        canvas.drawRoundRect(rect, r, r, fill)

        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(10f), dp(7f)), 0f)
        stroke.color = if (active) 0xFFFF5A5A.toInt() else 0x80FF5A5A.toInt()
        stroke.strokeWidth = if (active) dp(3f) else dp(1.8f)
        canvas.drawRoundRect(rect, r, r, stroke)
        stroke.pathEffect = null

        val text = if (active) "松手：取消" else "拖回此处松手取消"
        drawPill(
            canvas, rect.centerX(), rect.centerY(), text, active,
            0xFFFF5A5A.toInt(),
            dim = !active
        )
    }

    private val outerCancelRadius = 26f

    private val cancelStart = 0.90f

    /** 大面板态取消区：屏幕最底部 90~100% 全宽横条 */
    private fun drawCancelStrip(canvas: Canvas) {
        val h = height.toFloat()
        val top = h * cancelStart
        val active = zone == Zone.CANCEL
        val inset = dp(10f)
        val rect = RectF(inset, top + dp(6f), width - inset, h - dp(6f))
        val r = dp(20f)
        fill.color = if (active) 0x33FF5A5A else 0x0AFF5A5A
        canvas.drawRoundRect(rect, r, r, fill)

        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(10f), dp(7f)), 0f)
        stroke.color = if (active) 0xFFFF5A5A.toInt() else 0x80FF5A5A.toInt()
        stroke.strokeWidth = if (active) dp(3f) else dp(1.8f)
        canvas.drawRoundRect(rect, r, r, stroke)
        stroke.pathEffect = null

        val text = if (active) "松手：取消" else "拖到此处松手取消"
        drawPill(
            canvas, rect.centerX(), rect.centerY(), text, active,
            0xFFFF5A5A.toInt(),
            dim = !active
        )
    }

    private fun drawPill(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        text: String,
        active: Boolean,
        accent: Int,
        dim: Boolean = !active
    ) {
        labelPaint.color = if (dim) 0xCCFFFFFF.toInt() else 0xFFFFFFFF.toInt()
        labelPaint.textSize = dp(if (active) 17f else 13.5f)
        val tw = labelPaint.measureText(text)
        val padH = dp(18f)
        val padV = dp(10f)
        val pill = RectF(
            cx - tw / 2f - padH, cy - labelPaint.textSize / 2f - padV,
            cx + tw / 2f + padH, cy + labelPaint.textSize / 2f + padV
        )
        fill.color = if (active) 0xE6000000.toInt() else 0xA6000000.toInt()
        canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, fill)
        if (active) {
            stroke.color = accent
            stroke.strokeWidth = dp(1.8f)
            canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, stroke)
        }
        canvas.drawText(text, pill.centerX(), pill.centerY() + labelPaint.textSize / 3f, labelPaint)
    }

    /** 跟手浮标：62dp 圆 + 图标 + 下方标签 */
    private fun drawFinger(canvas: Canvas, ox: Float, oy: Float) {
        val r = dp(31f)
        val cx = fingerX - ox
        val cy = fingerY - oy - dp(46f)

        fill.color = 0x33000000
        canvas.drawCircle(cx, cy + dp(4f), r, fill)

        fill.color = 0xF2161A24.toInt()
        canvas.drawCircle(cx, cy, r, fill)
        stroke.color = 0x40FFFFFF
        stroke.strokeWidth = dp(1.5f)
        canvas.drawCircle(cx, cy, r, stroke)

        val icon = dragIcon
        if (icon != null) {
            val half = (r * 0.62f).toInt()
            canvas.save()
            path.reset()
            path.addCircle(cx, cy, r * 0.62f, Path.Direction.CW)
            canvas.clipPath(path)
            icon.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
            icon.draw(canvas)
            canvas.restore()
        }

        if (dragLabel.isNotEmpty()) {
            labelPaint.color = 0xFFFFFFFF.toInt()
            labelPaint.textSize = dp(12f)
            val tw = labelPaint.measureText(dragLabel)
            val padH = dp(10f)
            val pill = RectF(
                cx - tw / 2f - padH, cy + r + dp(6f),
                cx + tw / 2f + padH, cy + r + dp(6f) + dp(24f)
            )
            fill.color = 0xCC000000.toInt()
            canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, fill)
            canvas.drawText(dragLabel, pill.centerX(), pill.centerY() + dp(4f), labelPaint)
        }
    }

    /**
     * 按屏幕坐标判定落点：
     * 先看是否落在原 Dock 卡片矩形内（取消），再按 rawY 比例分上/中/下三区。
     */
    fun zoneAt(rawX: Float, rawY: Float): Zone {
        val h = if (height > 0) height.toFloat() else resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
        val r = rawY / h
        if (cancelStrip) {
            if (r >= cancelStart) return Zone.CANCEL
        } else if (!dockBounds.isEmpty && dockBounds.contains(rawX, rawY)) {
            return Zone.CANCEL
        }
        return when {
            r < topEnd -> Zone.TOP_SPLIT
            r < midEnd -> Zone.MINI
            else -> Zone.BOTTOM_SPLIT
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
