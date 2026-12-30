package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * HyperDock V2.5.2 贴底全宽半屏抽屉主窗口（Bottom Sheet）：
 *  - 移除顶部冗余拖拽横条与刺眼外黑线，仅保留柔和微阴影 + 单层细腻高光亮边；
 *  - 专精 5 列大图标（58dp / 横净距 ~21dp / 行净距 15dp），静止态舒适呈现 4 整行，第 5 行自然从浮标后方微透；
 *  - 应用网格贯通至抽屉底边，底部「搜索大胶囊 + 设置正圆」真正悬浮在滚动应用图标之上（带底部滚出余量确保末行不被遮挡）；
 *  - 浮标选用「标准玻璃 / 清透玻璃」时，通过同帧零拷贝 GPU RenderNode + AGSL RenderEffect 实时折射下方滚动的彩色应用图标（Salt Player 风格）；
 *  - 主抽屉底板保持引擎 A（BackgroundBlurDrawable 实时硬件模糊，默认「澎湃抽屉」背后视频 100% 实时）。
 */
class MainDockPanelView(context: Context) : View(context) {

    interface Listener {
        fun onTap(app: RootController.RecentApp)
        fun onOpenSearch()
        fun onOpenSettings()
        fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float)
        fun onDragCancel()
    }

    var listener: Listener? = null
    var iconLoader: ((String) -> Drawable?)? = null
    var onUserInteraction: (() -> Unit)? = null
    var onBackGesture: (() -> Unit)? = null

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            gear?.mutate()?.setTint(value.floatingIconColor)
            shortLabelCache.clear()
            invalidate()
        }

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

    // ===== V2.5.2 贴底全宽半屏抽屉与悬浮底栏规格 =====
    private val topShadowDp = 12f          // 柔和微阴影透明留白区（点击视为抽屉外）
    private val outerRadiusDp = DockTheme.TOP_SHEET_RADIUS_DP        // 仅顶部双圆角
    private val padXDp = 18.5f             // 411.4dp 屏宽下：5*58 + 4*21.1 + 2*18.5 = 411.4dp
    private val topAreaHDp = 0f            // 网格直达抽屉顶边 28dp 圆角裁剪线
    private val gridTopPadDp = 22f         // 静止时首行图标留白保持 22dp，滚动时可滑至顶边
    private val bottomBarTopGapDp = 12f
    private val bottomBarHDp = 48f
    private val minBottomPadDp = 22f
    private val defaultBottomInsetDp = 24f
    private val gesturePillWDp = 134f
    private val gesturePillHDp = 4f
    private val btnGapDp = 12f
    private val fadeTopDp = 6f           // 仅贴边 6dp 极轻柔羽化，避免图标提前消失

    // 专精 5 列大图标（58dp）+ 4 整行主可视区
    private val colCount = 5
    private val iconDp = 58f
    private val iconRadiusDp = 15.5f
    private val labelSp = 11.5f
    private val rowContentHDp = 79f        // 1dp top + 58dp icon + 6dp gap + ~14dp text
    private val rowGapDp = 15f
    private val visibleRows = 4

    /** 当宿主窗口已停在系统手势小白条上方时置为 true，避免重复叠加底部安全留白 */
    var windowStopsAboveNavBar: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    // 底部导航栏 / 手势条 inset（动态适配）
    private var navBottomInsetPx: Int = -1

    private fun bottomBarPadBottomPx(): Float {
        // V2.5.2: 移除装饰小白条后，浮标底边精确贴齐 18.5dp (与左右 padXDp 完全等距对称)
        return if (windowStopsAboveNavBar) dp(12f) else dp(padXDp)
    }

    private fun floatingFooterReservePx(): Float =
        dp(bottomBarTopGapDp) + dp(bottomBarHDp) + bottomBarPadBottomPx()

    /** 抽屉本体顶边相对本 View 顶边的偏移（上方为柔和外阴影透明留白） */
    fun sheetTopPx(): Int = dp(topShadowDp).roundToInt()

    // 双引擎渲染对象：主窗 + 悬浮搜索大胶囊 + 悬浮设置正圆
    private val panelBlur = GlassBlurHelper.LocalBlurRegion()
    private val searchBtnBlur = GlassBlurHelper.LocalBlurRegion()
    private val settingsBtnBlur = GlassBlurHelper.LocalBlurRegion()

    private val panelGlass = LiquidGlassEngine.SurfaceShaderHolder()
    private val searchLens = LiquidGlassEngine.InPanelLensNode("search-lens")
    private val settingsLens = LiquidGlassEngine.InPanelLensNode("settings-lens")
    private var gridRenderNode: Any? = null

    private var blurSuppressed = false

    // 零分配绘制对象
    private val panelShaderCache = GlassBlurHelper.ShaderCache()
    private val searchShaderCache = GlassBlurHelper.ShaderCache()
    private val settingsShaderCache = GlassBlurHelper.ShaderCache()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val pillShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gesturePillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tmpShadowRect = RectF()
    private val tmpPillClipPath = Path()
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }

    private var topFadeShader: LinearGradient? = null
    private val clipPath = Path()
    private val borderPath = Path()

    private val sheetRect = RectF()
    private val gridRect = RectF()
    private val searchBtnRect = RectF()
    private val settingsBtnRect = RectF()
    private val cellRect = RectF()
    private val iconRect = RectF()
    private val pressRect = RectF()

    private var gear: Drawable? = null
    private val shortLabelCache = HashMap<String, String>(128)
    private var invalidatePending = false
    private val invalidateRunnable = Runnable {
        invalidatePending = false
        invalidate()
    }
    private val onIconReady: () -> Unit = { scheduleInvalidate() }

    private enum class TouchMode { NONE, SCROLL_Y, DRAG, BTN }
    private enum class FooterBtn { NONE, SEARCH, SETTINGS }

    private val scroller = OverScroller(context)
    private val vc = ViewConfiguration.get(context)
    private val minFlingVel = vc.scaledMinimumFlingVelocity
    private val maxFlingVel = vc.scaledMaximumFlingVelocity
    private val slop = vc.scaledTouchSlop.toFloat().coerceAtLeast(dp(8f))

    private var touchMode = TouchMode.NONE
    private var pressedBtn = FooterBtn.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startOffsetY = 0f
    private var edgeSwipeSide = 0 // -1 left, +1 right, 0 none
    private var edgeBackFired = false
    private var offsetY = 0f
    private var activeIndex = -1
    private var pressedIndex = -1
    private var velocity: VelocityTracker? = null

    private val longPressMs = 185L

    private val longPressRunnable = Runnable {
        if (touchMode == TouchMode.NONE && activeIndex in apps.indices) {
            touchMode = TouchMode.DRAG
            pressedIndex = -1
            invalidate()
            listener?.onDragStart(apps[activeIndex], lastRawX, lastRawY)
        }
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (touchMode != TouchMode.NONE) {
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
        gear = try {
            resources.getDrawable(R.drawable.ic_gear, null)?.mutate()
        } catch (_: Throwable) {
            null
        }
        gear?.setTint(palette.floatingIconColor)
    }

    fun setBlurSuppressed(suppressed: Boolean) {
        if (blurSuppressed == suppressed) return
        blurSuppressed = suppressed
        panelBlur.setSuppressed(suppressed)
        searchBtnBlur.setSuppressed(suppressed)
        settingsBtnBlur.setSuppressed(suppressed)
        invalidate()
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

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val nextBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetBottom
        }
        if (nextBottom != navBottomInsetPx) {
            navBottomInsetPx = nextBottom
            requestLayout()
            invalidate()
        }
        return super.onApplyWindowInsets(insets)
    }

    private fun totalRows(): Int =
        if (apps.isEmpty()) 1 else ceil(apps.size.toDouble() / colCount.toDouble()).toInt().coerceAtLeast(1)

    private fun rowPitchPx(): Float = dp(rowContentHDp + rowGapDp)

    /** 滚动总内容高度：含底部悬浮胶囊/圆钮留白余量，确保最后一行应用可完整滚到浮标上方 */
    private fun contentHeightPx(): Float {
        val rows = totalRows()
        // V2.5.2 底部滚动对称校准：末行文字底到悬浮搜索胶囊顶净距 = bottomBarTopGapDp(12) + 6.5 = 18.5dp == padXDp
        val bottomScrollPadDp = (padXDp - bottomBarTopGapDp).coerceAtLeast(0f)
        return dp(gridTopPadDp) +
            dp(rowContentHDp) * rows +
            dp(rowGapDp) * (rows - 1) +
            floatingFooterReservePx() +
            dp(bottomScrollPadDp)
    }

    private fun gridHeightPx(): Float = gridRect.height().coerceAtLeast(0f)

    private fun maxOffsetY(): Float = (contentHeightPx() - gridHeightPx()).coerceAtLeast(0f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screenW = resources.displayMetrics.widthPixels
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            screenW
        } else {
            MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(screenW)
        }

        val fourRowsH = dp(gridTopPadDp) +
            dp(rowContentHDp) * visibleRows +
            dp(rowGapDp) * (visibleRows - 1)
        val desiredSheetH = (dp(topAreaHDp) + fourRowsH + floatingFooterReservePx()).roundToInt()
        val sheetH = if (maxHeightPx > 0) desiredSheetH.coerceAtMost(maxHeightPx) else desiredSheetH
        val totalH = sheetH + dp(topShadowDp).roundToInt()
        setMeasuredDimension(w, totalH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shortLabelCache.clear()
        rebuildLayoutRects(w.toFloat(), h.toFloat())
        offsetY = offsetY.coerceIn(0f, maxOffsetY())
    }

    private fun rebuildLayoutRects(w: Float, h: Float) {
        val sTop = dp(topShadowDp).coerceAtMost((h * 0.15f).coerceAtLeast(0f))
        sheetRect.set(0f, sTop, w, h)

        // 应用网格贯通至抽屉最底边（第 5 行及后续图标直接滚过底部浮标后方）
        val gridTop = sTop + dp(topAreaHDp)
        gridRect.set(0f, gridTop, w, h)

        // 顶部柔和透明渐隐（仅向下滚动后启用）
        val ft = dp(fadeTopDp)
        topFadeShader = LinearGradient(
            0f, gridTop, 0f, gridTop + ft,
            0xFF000000.toInt(), 0x00000000, Shader.TileMode.CLAMP
        )

        // 底部悬浮双按钮（避开底部手势条）
        val padX = dp(padXDp)
        val btnH = dp(bottomBarHDp)
        val btnBottom = h - bottomBarPadBottomPx()
        val btnTop = btnBottom - btnH
        val gap = dp(btnGapDp)

        settingsBtnRect.set(w - padX - btnH, btnTop, w - padX, btnBottom)
        searchBtnRect.set(padX, btnTop, settingsBtnRect.left - gap, btnBottom)
    }

    private fun colMetrics(): Triple<Float, Float, Float> {
        val padX = dp(padXDp)
        val iconSz = dp(iconDp)
        val usableW = (width - padX * 2f).coerceAtLeast(iconSz * colCount)
        val gapX = (usableW - iconSz * colCount) / (colCount - 1)
        val pitchX = iconSz + gapX
        val labelMaxW = iconSz + gapX * 0.85f
        return Triple(pitchX, gapX, labelMaxW)
    }

    private fun fillSlotRect(idx: Int, pitchX: Float, labelMaxW: Float, out: RectF) {
        val col = idx % colCount
        val row = idx / colCount
        val iconSz = dp(iconDp)
        val cx = dp(padXDp) + col * pitchX + iconSz / 2f
        val halfW = labelMaxW / 2f
        val y = gridRect.top + dp(gridTopPadDp) + row * rowPitchPx() - offsetY
        out.set(cx - halfW, y, cx + halfW, y + dp(rowContentHDp))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        panelBlur.attach(this)
        searchBtnBlur.attach(this)
        settingsBtnBlur.attach(this)
        requestApplyInsets()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = palette
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return
        val density = resources.displayMetrics.density
        val topR = dp(outerRadiusDp)

        // 1) 极柔和顶部外阴影（无刺眼黑线）
        if (!blurSuppressed) {
            GlassBlurHelper.drawTopSheetShadow(
                canvas = canvas,
                sheetRect = sheetRect,
                topRadiusPx = topR,
                shadowHeightPx = dp(topShadowDp),
                peakAlpha = p.panelSurface.topShadowAlpha,
                fillPaint = fillPaint,
                clipPath = clipPath,
                shaderCache = panelShaderCache
            )
        }

        // 2) 主抽屉底板（引擎 A 实时局部模糊「澎湃抽屉」默认 / 100% 固态 / 可选引擎 B）
        GlassBlurHelper.drawSheetSurface(
            view = this,
            canvas = canvas,
            sheetRect = sheetRect,
            topRadiusPx = topR,
            spec = p.panelSurface,
            blurRegion = panelBlur,
            glassHolder = panelGlass,
            fillPaint = fillPaint,
            clipPath = clipPath,
            shaderCache = panelShaderCache,
            density = density,
            suppressed = blurSuppressed
        )

        // 3) 应用网格（V2.0：所有非固态浮标均走同帧 GPU RenderNode 实时 blur(24)→sat(1.79)→AGSL 管线！）
        val useLiveLens = !blurSuppressed &&
            p.buttonSurface.style != DockTheme.STYLE_SOLID &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            canvas.isHardwareAccelerated

        val liveGridNode = if (useLiveLens) {
            recordGridIntoRenderNode(p, w.roundToInt(), h.roundToInt())
        } else {
            null
        }

        // 裁剪至抽屉圆角轮廓内绘制网格
        val extendBottom = sheetRect.bottom + topR
        clipPath.reset()
        clipPath.addRoundRect(sheetRect.left, sheetRect.top, sheetRect.right, extendBottom, topR, topR, Path.Direction.CW)
        val sheetSave = canvas.save()
        canvas.clipPath(clipPath)
        if (liveGridNode is RenderNode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            canvas.drawRenderNode(liveGridNode)
        } else {
            drawAppGrid(canvas, p)
        }
        canvas.restoreToCount(sheetSave)

        // 4) 底部悬浮双按钮（直接浮在滚动应用图标之上；引擎 B 实时折射下方 liveGridNode！）
        drawFloatingButtons(canvas, p, density, liveGridNode)

        // 5) 底部安全区手势小白条提示（全屏铺底下视觉对齐系统手势栏）

        // 6) 顶部单层细腻高光亮边（无外层刺眼深色描边）
        GlassBlurHelper.drawTopSheetDoubleBorder(
            canvas = canvas,
            sheetRect = sheetRect,
            topRadiusPx = topR,
            spec = p.panelSurface,
            strokePaint = strokePaint,
            borderPath = borderPath,
            density = density
        )
    }

    // V2.5.2: 已移除底部装饰小白条

    private fun recordGridIntoRenderNode(p: DockTheme.Palette, w: Int, h: Int): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || w <= 0 || h <= 0) return null
        return try {
            val node = (gridRenderNode as? RenderNode) ?: RenderNode("hyperdock-grid").also {
                gridRenderNode = it
            }
            node.setPosition(0, 0, w, h)
            val rec = node.beginRecording(w, h)
            drawAppGrid(rec, p)
            node.endRecording()
            node
        } catch (_: Throwable) {
            null
        }
    }

    private fun drawAppGrid(canvas: Canvas, p: DockTheme.Palette) {
        if (apps.isEmpty()) {
            labelPaint.clearShadowLayer()
            labelPaint.color = p.textMuted
            labelPaint.textSize = sp(13f)
            canvas.drawText("正在加载应用列表…", gridRect.centerX(), gridRect.centerY() - dp(30f), labelPaint)
            return
        }

        val (pitchX, _, labelMaxW) = colMetrics()
        val iconSz = dp(iconDp)
        val innerR = dp(iconRadiusDp)
        val rowPitch = rowPitchPx()

        labelPaint.textSize = sp(labelSp)
        if (p.panelSurface.needsTextShadow) {
            labelPaint.setShadowLayer(dp(2.5f), 0f, dp(0.8f), p.panelSurface.textShadowColor)
        } else {
            labelPaint.clearShadowLayer()
        }
        val fmL = labelPaint.fontMetrics

        val firstRow = ((offsetY - dp(16f)) / rowPitch).toInt().coerceAtLeast(0)
        val lastRow = ((offsetY + gridRect.height() + dp(16f)) / rowPitch).toInt()
        val startIdx = (firstRow * colCount).coerceIn(0, apps.size)
        val endIdx = ((lastRow + 1) * colCount - 1).coerceAtMost(apps.lastIndex)

        val needTopFade = offsetY > dp(1.5f)
        val layerSave = if (needTopFade) {
            canvas.saveLayer(gridRect, null)
        } else {
            val s = canvas.save()
            canvas.clipRect(gridRect)
            s
        }

        for (i in startIdx..endIdx) {
            fillSlotRect(i, pitchX, labelMaxW, cellRect)
            if (cellRect.bottom < gridRect.top - dp(8f)) continue
            if (cellRect.top > gridRect.bottom + dp(8f)) break

            val app = apps[i]
            val iconLeft = cellRect.centerX() - iconSz / 2f
            val iconTop = cellRect.top + dp(1f)
            iconRect.set(iconLeft, iconTop, iconLeft + iconSz, iconTop + iconSz)

            if (i == pressedIndex) {
                fillPaint.shader = null
                fillPaint.color = p.pressedBg
                pressRect.set(
                    iconRect.left - dp(4f),
                    iconRect.top - dp(4f),
                    iconRect.right + dp(4f),
                    iconRect.bottom + dp(4f)
                )
                canvas.drawRoundRect(pressRect, innerR + dp(3f), innerR + dp(3f), fillPaint)
            }

            val bmp = IconBitmapCache.get(app.pkg)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, iconRect, bmpPaint)
            } else {
                fillPaint.shader = null
                fillPaint.color = p.iconFallbackBg
                canvas.drawRoundRect(iconRect, innerR, innerR, fillPaint)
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
                TextUtils.ellipsize(app.label, labelPaint, labelMaxW, TextUtils.TruncateAt.END).toString()
            }
            val ly = iconRect.bottom + dp(6f) - fmL.ascent
            canvas.drawText(shortLabel, cellRect.centerX(), ly, labelPaint)
        }

        if (needTopFade && topFadeShader != null) {
            fadePaint.shader = topFadeShader
            canvas.drawRect(gridRect.left, gridRect.top, gridRect.right, gridRect.top + dp(fadeTopDp), fadePaint)
        }
        fadePaint.shader = null
        canvas.restoreToCount(layerSave)
        labelPaint.clearShadowLayer()

        // 后台异步预取前后两行图标
        val prefetchStart = (startIdx - colCount).coerceAtLeast(0)
        val prefetchEnd = (endIdx + colCount * 2).coerceAtMost(apps.lastIndex)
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

    private fun drawFloatingButtons(
        canvas: Canvas,
        p: DockTheme.Palette,
        density: Float,
        liveGridNode: Any?
    ) {
        val btnSpec = p.buttonSurface
        val btnR = searchBtnRect.height() / 2f
        val useIndepBlur = !blurSuppressed && p.allowIndependentButtonBlur && btnSpec.wantsBlur

        if (!useIndepBlur) {
            searchBtnBlur.hideNow()
            settingsBtnBlur.hideNow()
        }

        // 0) 悬浮按钮外阴影（shadowAlpha = 28%）
        if (!blurSuppressed && btnSpec.lensShadowAlpha > 0.01f) {
            drawFloatingButtonShadow(canvas, searchBtnRect, btnR, btnSpec.lensShadowAlpha, p.isDark)
            drawFloatingButtonShadow(canvas, settingsBtnRect, btnR, btnSpec.lensShadowAlpha, p.isDark)
        }

        // 1) 悬浮搜索大胶囊
        val searchByLens = !blurSuppressed &&
            liveGridNode != null &&
            searchLens.draw(
                canvas = canvas,
                sourceGridNode = liveGridNode,
                rect = searchBtnRect,
                cornerRadiusPx = btnR,
                backdropTintColor = if (p.isDark) 0xFF1A1E28.toInt() else 0xFFF5F7FA.toInt(),
                spec = btnSpec,
                density = density
            )
        if (searchByLens) {
            searchBtnBlur.hideNow()
            drawButtonSpecularRim(canvas, searchBtnRect, btnR, p, btnSpec, density, searchShaderCache)
        } else {
            GlassBlurHelper.drawSurfaceRoundRect(
                view = this,
                canvas = canvas,
                rect = searchBtnRect,
                cornerRadiusPx = btnR,
                spec = btnSpec,
                blurRegion = if (useIndepBlur) searchBtnBlur else null,
                fillPaint = fillPaint,
                strokePaint = strokePaint,
                clipPath = clipPath,
                density = density,
                shaderCache = searchShaderCache,
                drawStroke = true,
                blurSuppressed = blurSuppressed
            )
        }
        if (pressedBtn == FooterBtn.SEARCH) {
            fillPaint.shader = null
            fillPaint.color = p.pressedBg
            canvas.drawRoundRect(searchBtnRect, btnR, btnR, fillPaint)
        }
        drawSearchButtonContent(canvas, searchBtnRect, p)

        // 2) 悬浮设置正圆
        val settingsByLens = !blurSuppressed &&
            liveGridNode != null &&
            settingsLens.draw(
                canvas = canvas,
                sourceGridNode = liveGridNode,
                rect = settingsBtnRect,
                cornerRadiusPx = btnR,
                backdropTintColor = if (p.isDark) 0xFF1A1E28.toInt() else 0xFFF5F7FA.toInt(),
                spec = btnSpec,
                density = density
            )
        if (settingsByLens) {
            settingsBtnBlur.hideNow()
            drawButtonSpecularRim(canvas, settingsBtnRect, btnR, p, btnSpec, density, settingsShaderCache)
        } else {
            GlassBlurHelper.drawSurfaceRoundRect(
                view = this,
                canvas = canvas,
                rect = settingsBtnRect,
                cornerRadiusPx = btnR,
                spec = btnSpec,
                blurRegion = if (useIndepBlur) settingsBtnBlur else null,
                fillPaint = fillPaint,
                strokePaint = strokePaint,
                clipPath = clipPath,
                density = density,
                shaderCache = settingsShaderCache,
                drawStroke = true,
                blurSuppressed = blurSuppressed
            )
        }
        if (pressedBtn == FooterBtn.SETTINGS) {
            fillPaint.shader = null
            fillPaint.color = p.pressedBg
            canvas.drawRoundRect(settingsBtnRect, btnR, btnR, fillPaint)
        }
        gear?.let { g ->
            val gs = dp(21f).roundToInt()
            val gx = (settingsBtnRect.centerX() - gs / 2f).roundToInt()
            val gy = (settingsBtnRect.centerY() - gs / 2f).roundToInt()
            g.setBounds(gx, gy, gx + gs, gy + gs)
            g.draw(canvas)
        }
    }

    private fun drawFloatingButtonShadow(canvas: Canvas, rect: RectF, r: Float, alpha: Float, isDark: Boolean) {
        val effAlpha = if (isDark) alpha else alpha * 0.55f
        val a1 = (effAlpha * 0.42f * 255f).roundToInt().coerceIn(0, 255)
        val a2 = (effAlpha * 0.22f * 255f).roundToInt().coerceIn(0, 255)
        val offY = dp(if (isDark) 4f else 3f)
        val spread = dp(if (isDark) 1.5f else 1.2f)
        val save = canvas.save()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 挖空胶囊内部，防止黑色外阴影穿透半透明纯白玻璃造成发灰
            tmpPillClipPath.reset()
            tmpPillClipPath.addRoundRect(rect, r, r, Path.Direction.CW)
            canvas.clipOutPath(tmpPillClipPath)
        }
        pillShadowPaint.color = a2 shl 24
        tmpShadowRect.set(rect.left - spread, rect.top + offY - spread * 0.4f, rect.right + spread, rect.bottom + offY + spread)
        canvas.drawRoundRect(tmpShadowRect, r + spread, r + spread, pillShadowPaint)
        pillShadowPaint.color = a1 shl 24
        tmpShadowRect.set(rect.left, rect.top + dp(1.8f), rect.right, rect.bottom + dp(2.2f))
        canvas.drawRoundRect(tmpShadowRect, r, r, pillShadowPaint)
        canvas.restoreToCount(save)
    }

    /** V2.0 锐利极细高光边（alpha = 60%, strokeWidth = max(0.25dp, 1px)） */
    private fun drawButtonSpecularRim(
        canvas: Canvas,
        rect: RectF,
        r: Float,
        p: DockTheme.Palette,
        spec: DockTheme.SurfaceSpec,
        density: Float,
        cache: GlassBlurHelper.ShaderCache
    ) {
        val sw = maxOf(spec.specularRimWidthDp * density, 1f)
        val rimAlpha = (spec.specularRimAlpha * 255f).roundToInt().coerceIn(0, 255)
        val topCol = (rimAlpha shl 24) or 0x00FFFFFF
        val botCol = if (p.isDark) ((rimAlpha / 3) shl 24) or 0x00FFFFFF else (((rimAlpha * 0.58f).roundToInt().coerceIn(0, 255)) shl 24) or 0x00FFFFFF
        strokePaint.strokeWidth = sw
        strokePaint.shader = cache.getStroke(rect.top, rect.bottom, topCol, botCol)
        val inset = sw * 0.5f
        val sr = (r - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(
            rect.left + inset, rect.top + inset,
            rect.right - inset, rect.bottom - inset,
            sr, sr, strokePaint
        )
        strokePaint.shader = null
    }

    private fun drawSearchButtonContent(canvas: Canvas, rect: RectF, p: DockTheme.Palette) {
        val label = "搜索应用"
        btnTextPaint.textSize = sp(14f)
        btnTextPaint.color = p.floatingPlaceholderColor
        if (p.buttonSurface.needsTextShadow) {
            btnTextPaint.setShadowLayer(dp(2f), 0f, dp(0.6f), p.buttonSurface.textShadowColor)
        } else {
            btnTextPaint.clearShadowLayer()
        }
        val tw = btnTextPaint.measureText(label)
        val iconW = dp(16f)
        val gap = dp(8f)
        val total = iconW + gap + tw
        val startX = rect.centerX() - total / 2f
        val cy = rect.centerY()

        val mr = dp(5.5f)
        val mcx = startX + mr + dp(1f)
        val mcy = cy - dp(1f)
        iconStrokePaint.color = p.floatingIconColor
        iconStrokePaint.strokeWidth = dp(1.8f)
        canvas.drawCircle(mcx, mcy, mr, iconStrokePaint)
        canvas.drawLine(
            mcx + mr * 0.72f, mcy + mr * 0.72f,
            mcx + mr * 0.72f + dp(4.5f), mcy + mr * 0.72f + dp(4.5f),
            iconStrokePaint
        )

        val fm = btnTextPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, startX + iconW + gap, textY, btnTextPaint)
        btnTextPaint.clearShadowLayer()
    }

    private fun hitFooterBtn(x: Float, y: Float): FooterBtn {
        val pad = dp(4f)
        if (x >= searchBtnRect.left - pad && x <= searchBtnRect.right + pad &&
            y >= searchBtnRect.top - pad && y <= searchBtnRect.bottom + pad
        ) {
            return FooterBtn.SEARCH
        }
        if (x >= settingsBtnRect.left - pad && x <= settingsBtnRect.right + pad &&
            y >= settingsBtnRect.top - pad && y <= settingsBtnRect.bottom + pad
        ) {
            return FooterBtn.SETTINGS
        }
        return FooterBtn.NONE
    }

    private fun indexAt(x: Float, y: Float): Int {
        if (y < gridRect.top || y > gridRect.bottom || apps.isEmpty()) return -1
        val (pitchX, gapX, labelMaxW) = colMetrics()
        val row = ((y - gridRect.top - dp(gridTopPadDp) + offsetY) / rowPitchPx()).toInt()
        val col = ((x - dp(padXDp) + gapX / 2f) / pitchX).toInt()
        if (row < 0 || col !in 0 until colCount) return -1
        val idx = row * colCount + col
        if (idx !in apps.indices) return -1
        fillSlotRect(idx, pitchX, labelMaxW, cellRect)
        return if (cellRect.contains(x, y)) idx else -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.y < sheetRect.top) return false
                onUserInteraction?.invoke()
                removeCallbacks(longPressRunnable)
                removeCallbacks(flingRunnable)
                if (!scroller.isFinished) scroller.abortAnimation()
                downX = e.x
                downY = e.y
                lastRawX = e.rawX
                lastRawY = e.rawY
                startOffsetY = offsetY
                edgeBackFired = false
                val edgeZone = dp(22f)
                edgeSwipeSide = when {
                    e.x <= edgeZone -> -1
                    e.x >= width - edgeZone -> 1
                    else -> 0
                }
                touchMode = TouchMode.NONE
                pressedBtn = FooterBtn.NONE
                activeIndex = -1
                pressedIndex = -1

                // 优先命中悬浮在网格上方的搜索胶囊与设置正圆
                val btn = hitFooterBtn(e.x, e.y)
                if (btn != FooterBtn.NONE) {
                    touchMode = TouchMode.BTN
                    pressedBtn = btn
                    invalidate()
                    return true
                }

                activeIndex = indexAt(e.x, e.y)
                pressedIndex = activeIndex
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                if (activeIndex >= 0) postDelayed(longPressRunnable, longPressMs)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                lastRawX = e.rawX
                lastRawY = e.rawY
                val dx = e.x - downX
                val dy = e.y - downY
                if (edgeBackFired) return true
                if (edgeSwipeSide != 0 && touchMode != TouchMode.DRAG) {
                    val inward = (edgeSwipeSide == -1 && dx > dp(34f)) ||
                        (edgeSwipeSide == 1 && dx < -dp(34f))
                    if (inward && abs(dx) > abs(dy) * 1.35f) {
                        edgeBackFired = true
                        edgeSwipeSide = 0
                        removeCallbacks(longPressRunnable)
                        removeCallbacks(flingRunnable)
                        if (!scroller.isFinished) scroller.abortAnimation()
                        resetTouch()
                        onBackGesture?.invoke()
                        return true
                    }
                }
                when (touchMode) {
                    TouchMode.BTN -> {
                        val now = hitFooterBtn(e.x, e.y)
                        if (now != pressedBtn) {
                            pressedBtn = now
                            invalidate()
                        }
                    }
                    TouchMode.NONE -> {
                        velocity?.addMovement(e)
                        if (hypot(dx, dy) > slop * 0.7f) removeCallbacks(longPressRunnable)
                        if (abs(dy) > slop && abs(dy) >= abs(dx) && maxOffsetY() > 0f) {
                            touchMode = TouchMode.SCROLL_Y
                            downY = e.y
                            startOffsetY = offsetY
                            pressedIndex = -1
                            invalidate()
                        }
                    }
                    TouchMode.SCROLL_Y -> {
                        velocity?.addMovement(e)
                        offsetY = (startOffsetY - (e.y - downY)).coerceIn(0f, maxOffsetY())
                        invalidate()
                    }
                    TouchMode.DRAG -> listener?.onDragMove(e.rawX, e.rawY)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (edgeBackFired) { edgeBackFired = false; return true }
                edgeSwipeSide = 0
                onUserInteraction?.invoke()
                removeCallbacks(longPressRunnable)
                when (touchMode) {
                    TouchMode.BTN -> {
                        val target = hitFooterBtn(e.x, e.y)
                        val fire = target != FooterBtn.NONE && target == pressedBtn
                        resetTouch()
                        if (fire) {
                            performClick()
                            when (target) {
                                FooterBtn.SEARCH -> listener?.onOpenSearch()
                                FooterBtn.SETTINGS -> listener?.onOpenSettings()
                                FooterBtn.NONE -> Unit
                            }
                        }
                        return true
                    }
                    TouchMode.SCROLL_Y -> {
                        velocity?.addMovement(e)
                        velocity?.computeCurrentVelocity(1000, maxFlingVel.toFloat())
                        val vy = (velocity?.yVelocity ?: 0f).roundToInt()
                        val max = maxOffsetY().roundToInt()
                        if (max > 0 && abs(vy) >= minFlingVel) {
                            scroller.fling(0, offsetY.roundToInt(), 0, -vy, 0, 0, 0, max)
                            postOnAnimation(flingRunnable)
                        }
                    }
                    TouchMode.DRAG -> listener?.onDragEnd(e.rawX, e.rawY)
                    TouchMode.NONE -> {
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
                edgeSwipeSide = 0
                edgeBackFired = false
                removeCallbacks(longPressRunnable)
                val wasDrag = touchMode == TouchMode.DRAG
                resetTouch()
                if (wasDrag) listener?.onDragCancel()
                return true
            }
            else -> return super.onTouchEvent(e)
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun resetTouch() {
        touchMode = TouchMode.NONE
        pressedBtn = FooterBtn.NONE
        activeIndex = -1
        pressedIndex = -1
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(invalidateRunnable)
        removeCallbacks(flingRunnable)
        scroller.abortAnimation()
        invalidatePending = false
        velocity?.recycle()
        velocity = null
        panelBlur.release()
        searchBtnBlur.release()
        settingsBtnBlur.release()
        panelGlass.release()
        searchLens.release()
        settingsLens.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { (gridRenderNode as? RenderNode)?.discardDisplayList() }
        }
        gridRenderNode = null
        blurSuppressed = false
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
