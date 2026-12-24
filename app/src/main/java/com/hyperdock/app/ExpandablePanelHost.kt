package com.hyperdock.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * V1.5.2 固定窗口尺寸的可扩展面板宿主：
 *  - 窗口总高度在显示期间保持恒定（allAppsHeight + 12dp + 48dp），彻底杜绝 WindowManager 重算尺寸导致的整窗跳动/重新拉起感；
 *  - 底部三钮 [actionBar] 锁死在容器最底部，切换「最近应用 ↔ 全部应用」时纹丝不动；
 *  - 上方卡片区域通过 Canvas 圆角裁剪 + 平滑高度插值，从当前最近应用高度向上平滑扩展展开（收起时向下平滑收缩），全程 0 requestLayout。
 */
class ExpandablePanelHost(
    context: Context,
    val dockBar: DockBarView,
    val allAppsView: AllAppsView,
    val actionBar: BottomActionBarView
) : FrameLayout(context) {

    var onBlankTap: (() -> Unit)? = null
    var onVisibleBoundsChanged: (() -> Unit)? = null

    /** V1.5.4：按最终屏幕矩形去重（而非按 currentHeightPx 跳过），保证二次呼出必发 GUARD ON；窗口卸载时可立即取消。 */
    private val lastReportedRect = Rect()
    private val notifyBoundsRunnable = Runnable {
        if (!isAttachedToWindow) return@Runnable
        val r = Rect()
        if (getVisibleScreenRect(r) && r != lastReportedRect) {
            lastReportedRect.set(r)
            onVisibleBoundsChanged?.invoke()
        }
    }

    private fun scheduleBoundsNotify() {
        removeCallbacks(notifyBoundsRunnable)
        post(notifyBoundsRunnable)
    }

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            dockBar.palette = value
            allAppsView.palette = value
            actionBar.palette = value
            cardContainer.palette = value
            cardContainer.invalidate()
        }

    val isExpanded: Boolean
        get() = expanded

    val isAnimating: Boolean
        get() = animator?.isRunning == true

    private val gapPx = dp(12f).roundToInt()
    private val barHeightPx = dp(48f).roundToInt()
    private val cardBottomOffsetPx = gapPx + barHeightPx

    private val cardContainer = CardExpandContainer(context)
    private var expanded = false
    private var animator: ValueAnimator? = null
    private var blankTapConsumed = false
    private val tmpLoc = IntArray(2)

    private val expandInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val collapseInterpolator = PathInterpolator(0.25f, 0.9f, 0.35f, 1.0f)

    init {
        clipChildren = false
        clipToPadding = false
        isFocusable = false

        // 上方卡片扩展容器（底边锁死在 actionBar 上方 12dp）
        cardContainer.addView(
            dockBar,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        cardContainer.addView(
            allAppsView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        addView(
            cardContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = cardBottomOffsetPx
            }
        )

        // 底部三钮操作栏（锁死在最底端，切换态时坐标 0 偏移）
        addView(
            actionBar,
            LayoutParams(LayoutParams.WRAP_CONTENT, barHeightPx, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )

        // 默认常态：显示 dockBar，保留 allAppsView 为 INVISIBLE 占位，避免首次展开触发 WindowManager 重新测量
        dockBar.visibility = View.VISIBLE
        dockBar.alpha = 1f
        allAppsView.visibility = View.INVISIBLE
        allAppsView.alpha = 0f
        actionBar.allAppsActive = false
    }

    /** 每次从 HIDDEN 呼出前重置为常态（无动画，直接锁定常态高度）。 */
    fun resetToNormalImmediate() {
        cancelAnimator()
        expanded = false
        actionBar.allAppsActive = false
        dockBar.visibility = View.VISIBLE
        dockBar.alpha = 1f
        dockBar.translationY = 0f
        allAppsView.visibility = View.INVISIBLE
        allAppsView.alpha = 0f
        allAppsView.translationY = 0f
        cardContainer.morphing = false
        cardContainer.currentHeightPx = dockBar.measuredHeight.toFloat().takeIf { it > 0f } ?: dp(148f)
        cardContainer.invalidate()
    }

    /** 切换「最近应用 ↔ 全部应用」：底部三钮不动，上方卡片平滑向上扩展 / 向下收缩。 */
    fun setExpanded(targetExpanded: Boolean, animate: Boolean = true) {
        if (expanded == targetExpanded && !isAnimating) return
        expanded = targetExpanded
        actionBar.allAppsActive = targetExpanded

        val dockH = measureCardHeight(dockBar)
        val allH = measureCardHeight(allAppsView).coerceAtLeast(dockH)
        val targetH = if (targetExpanded) allH else dockH

        if (!animate || width <= 0 || height <= 0) {
            cancelAnimator()
            dockBar.visibility = if (targetExpanded) View.INVISIBLE else View.VISIBLE
            dockBar.alpha = if (targetExpanded) 0f else 1f
            allAppsView.visibility = if (targetExpanded) View.VISIBLE else View.INVISIBLE
            allAppsView.alpha = if (targetExpanded) 1f else 0f
            allAppsView.translationY = 0f
            cardContainer.morphing = false
            cardContainer.currentHeightPx = targetH
            cardContainer.invalidate()
            if (isAttachedToWindow) onVisibleBoundsChanged?.invoke()
            return
        }

        val startH = if (cardContainer.currentHeightPx > 0f) {
            cardContainer.currentHeightPx
        } else {
            if (targetExpanded) dockH else allH
        }
        cancelAnimator()

        dockBar.visibility = View.VISIBLE
        allAppsView.visibility = View.VISIBLE
        cardContainer.morphing = true

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (targetExpanded) 240L else 200L
            interpolator = if (targetExpanded) expandInterpolator else collapseInterpolator
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                val curH = startH + (targetH - startH) * p
                cardContainer.currentHeightPx = curH

                // 全部应用内容跟随上升/下降的顶边平滑滑动，并做快速交叉淡入淡出
                allAppsView.translationY = (allH - curH).coerceAtLeast(0f)
                if (targetExpanded) {
                    dockBar.alpha = (1f - p / 0.42f).coerceIn(0f, 1f)
                    allAppsView.alpha = ((p - 0.16f) / 0.64f).coerceIn(0f, 1f)
                } else {
                    allAppsView.alpha = (1f - p / 0.50f).coerceIn(0f, 1f)
                    dockBar.alpha = ((p - 0.25f) / 0.60f).coerceIn(0f, 1f)
                }
                cardContainer.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    animator = null
                    cardContainer.morphing = false
                    cardContainer.currentHeightPx = targetH
                    allAppsView.translationY = 0f
                    if (expanded) {
                        dockBar.visibility = View.INVISIBLE
                        dockBar.alpha = 0f
                        allAppsView.visibility = View.VISIBLE
                        allAppsView.alpha = 1f
                    } else {
                        allAppsView.visibility = View.INVISIBLE
                        allAppsView.alpha = 0f
                        dockBar.visibility = View.VISIBLE
                        dockBar.alpha = 1f
                    }
                    cardContainer.invalidate()
                    if (isAttachedToWindow) onVisibleBoundsChanged?.invoke()
                }
            })
        }
        animator = anim
        anim.start()
        if (isAttachedToWindow) onVisibleBoundsChanged?.invoke()
    }

    /** 仅在初次从 HIDDEN 呼出时播放轻微淡入上浮，切换态时绝不调用。 */
    fun playInitialSummonAnim() {
        animate().cancel()
        alpha = 0f
        translationY = dp(16f)
        animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(140L)
            .setInterpolator(expandInterpolator)
            .withEndAction { if (isAttachedToWindow) scheduleBoundsNotify() }
            .start()
    }

    fun cancelAnimator() {
        animator?.cancel()
        animator = null
    }

    /** 计算当前屏幕可见区域的精确边界（用于更新 hd_touchd 的 GUARD 矩形，不含上方透明空白区）。 */
    fun getVisibleScreenRect(out: Rect): Boolean {
        if (!isAttachedToWindow || width <= 0 || height <= 0) return false
        getLocationOnScreen(tmpLoc)
        // V1.5.4：抵消呼出/动画位移（translationY 等），始终上报最终落位的真实屏幕矩形
        val baseX = tmpLoc[0] - translationX.roundToInt()
        val baseY = tmpLoc[1] - translationY.roundToInt()
        val visibleTopInHost = visibleCardTopInHost().roundToInt().coerceIn(0, height)
        out.set(baseX, baseY + visibleTopInHost, baseX + width, baseY + height)
        return !out.isEmpty
    }

    private fun visibleCardTopInHost(): Float {
        val cardH = when {
            isAnimating -> cardContainer.currentHeightPx
            expanded -> allAppsView.measuredHeight.toFloat()
            else -> dockBar.measuredHeight.toFloat()
        }.coerceAtLeast(0f)
        return (height - cardBottomOffsetPx - cardH).coerceAtLeast(0f)
    }

    private fun measureCardHeight(v: View): Float {
        if (v.measuredHeight > 0) return v.measuredHeight.toFloat()
        val wSpec = MeasureSpec.makeMeasureSpec(
            width.takeIf { it > 0 } ?: dp(352f).roundToInt(),
            MeasureSpec.AT_MOST
        )
        val hSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        v.measure(wSpec, hSpec)
        return v.measuredHeight.toFloat()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!isAnimating) {
            val targetH = if (expanded) allAppsView.measuredHeight.toFloat() else dockBar.measuredHeight.toFloat()
            if (targetH > 0f && cardContainer.currentHeightPx != targetH) {
                cardContainer.currentHeightPx = targetH
                cardContainer.invalidate()
            }
            // V1.5.4：无论高度是否变化都调度上报，由 lastReportedRect 去重
            scheduleBoundsNotify()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                blankTapConsumed = false
                // 点击位于当前可见卡片上方的透明区域：直接收起悬浮层
                if (ev.y < visibleCardTopInHost()) {
                    blankTapConsumed = true
                    onBlankTap?.invoke()
                    return true
                }
                // 动画期间仍允许点击底部三钮随时反向切换，仅屏蔽上方渐变卡片误触
                if (isAnimating && ev.y < height - cardBottomOffsetPx) {
                    return true
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (blankTapConsumed) {
                    if (ev.actionMasked != MotionEvent.ACTION_MOVE) blankTapConsumed = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastReportedRect.setEmpty()
        scheduleBoundsNotify()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(notifyBoundsRunnable)
        lastReportedRect.setEmpty()
        cancelAnimator()
        animate().cancel()
        super.onDetachedFromWindow()
    }

    /** 内部卡片裁剪与形态过渡容器：在动画帧内负责统一圆角底板、高光、裁剪与描边。 */
    private inner class CardExpandContainer(context: Context) : FrameLayout(context) {
        var palette: DockTheme.Palette = DockTheme.DARK
        var morphing: Boolean = false
        var currentHeightPx: Float = 0f

        private val outerRadiusPx = dp(26f)
        private val clipPath = Path()
        private val cardRect = RectF()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1f)
        }

        init {
            setWillNotDraw(true)
            clipChildren = false
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (!morphing) {
                super.dispatchDraw(canvas)
                return
            }
            val w = width.toFloat()
            val h = height.toFloat()
            val curH = currentHeightPx.coerceIn(outerRadiusPx * 2f, h)
            val top = (h - curH).coerceAtLeast(0f)
            cardRect.set(0f, top, w, h)

            val save = canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(cardRect, outerRadiusPx, outerRadiusPx, Path.Direction.CW)
            canvas.clipPath(clipPath)

            // 统一过渡底板 + 顶部微高光，避免交叉淡入淡出时出现双层边框或缝隙
            bgPaint.color = palette.panelBg
            canvas.drawRect(cardRect, bgPaint)
            bgPaint.color = palette.panelHighlight
            canvas.drawRect(0f, top, w, top + curH * 0.28f, bgPaint)

            super.dispatchDraw(canvas)
            canvas.restoreToCount(save)

            // 统一外描边，保证扩展/收缩全程四角圆滑锐利
            strokePaint.color = palette.panelStroke
            canvas.drawRoundRect(cardRect, outerRadiusPx, outerRadiusPx, strokePaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
