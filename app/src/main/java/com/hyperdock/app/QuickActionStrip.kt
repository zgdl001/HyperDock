package com.hyperdock.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout

/** Independent icon-only capsule; uses the exact Dock panel material and blur pipeline. */
class QuickActionStrip(
    context: Context,
    private val onAction: (RootController.RecentApp) -> Unit,
    private val onDismiss: () -> Unit,
    private val onInteraction: () -> Unit
) : FrameLayout(context) {
    companion object {
        const val HEIGHT_DP = 64
        private const val CARD_HEIGHT_DP = 54
        private const val CELL_WIDTH_DP = 50
        private const val ICON_DP = 36
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private var lastKey: List<String> = emptyList()
    private var lastPalette: DockTheme.Palette? = null
    private var lastWidth = -1
    private var cardWidth = 0
    private val region = GlassBlurHelper.LocalBlurRegion()
    private val glass = LiquidGlassEngine.SurfaceShaderHolder()
    private val shaders = GlassBlurHelper.ShaderCache()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clip = Path()
    private val capsuleRect = RectF()

    init {
        setWillNotDraw(false)
        isClickable = true
        setOnClickListener { onDismiss() }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = lastPalette ?: return
        if (cardWidth <= 0 || width <= 0) { region.hideNow(); return }
        val left = (width - cardWidth) / 2f
        val inset = resources.displayMetrics.density * 0.5f
        capsuleRect.set(left + inset, inset, left + cardWidth - inset, dp(CARD_HEIGHT_DP) - inset)
        val radius = capsuleRect.height() / 2f
        val spec = p.panelSurface
        // A failed optional blur must not crash the Dock. Use its solid theme as fallback.
        val checkpoint = canvas.save()
        try {
            if (spec.wantsBlur) region.attach(this)
            // Match the main sheet's graceful fallback: same tint even if live blur is unavailable.
            GlassBlurHelper.drawSurfaceRoundRect(
                view = this, canvas = canvas, rect = capsuleRect, cornerRadiusPx = radius,
                spec = spec, blurRegion = region, fillPaint = fill, strokePaint = stroke,
                clipPath = clip, density = resources.displayMetrics.density, shaderCache = shaders,
                drawStroke = true, glassHolder = glass
            )
        } catch (t: Throwable) {
            Log.w("HyperDock", "quick capsule material unavailable; using solid Dock surface", t)
            canvas.restoreToCount(checkpoint)
            region.hideNow()
            fill.shader = null
            fill.color = spec.fillColor
            canvas.drawRoundRect(capsuleRect, radius, radius, fill)
            return
        }
        canvas.restoreToCount(checkpoint)
    }

    override fun onDetachedFromWindow() {
        region.release()
        glass.release()
        super.onDetachedFromWindow()
    }

    fun render(apps: List<RootController.RecentApp>, palette: DockTheme.Palette, widthPx: Int) {
        val key = apps.map { it.pkg + ":" + it.label + ":" + System.identityHashCode(it.icon) }
        if (key == lastKey && palette == lastPalette && widthPx == lastWidth) return
        lastKey = key
        lastPalette = palette
        lastWidth = widthPx
        removeAllViews()
        if (apps.isEmpty()) {
            cardWidth = 0
            region.hideNow()
            invalidate()
            return
        }
        cardWidth = (dp(CELL_WIDTH_DP) * apps.size + dp(16))
            .coerceAtMost((widthPx - dp(32)).coerceAtLeast(1))
        val card = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isClickable = true
            // The capsule material is drawn by the parent; this only clips scrolling icons.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
                }
            }
            clipToOutline = true
            setOnTouchListener { _, _ -> onInteraction(); false }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        for (app in apps) {
            val item = FrameLayout(context).apply {
                contentDescription = app.label
                tooltipText = app.label
                isClickable = true
                isFocusable = true
                background = RippleDrawable(ColorStateList.valueOf(palette.pressedBg), null,
                    GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(22).toFloat() })
                setOnClickListener { onInteraction(); onAction(app) }
            }
            val drawable = runCatching {
                app.icon?.constantState?.newDrawable(resources)?.mutate()
                    ?: app.icon ?: context.packageManager.getApplicationIcon(app.component.packageName)
            }.getOrNull()
            item.addView(ImageView(context).apply {
                setImageDrawable(drawable ?: context.getDrawable(android.R.drawable.sym_def_app_icon))
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP), Gravity.CENTER))
            row.addView(item, LinearLayout.LayoutParams(dp(CELL_WIDTH_DP), dp(CARD_HEIGHT_DP)))
        }
        card.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(card, FrameLayout.LayoutParams(cardWidth, dp(CARD_HEIGHT_DP), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        invalidate()
    }
}
