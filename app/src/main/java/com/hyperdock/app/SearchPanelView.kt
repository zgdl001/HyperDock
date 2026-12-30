package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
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
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 全宽底部双引擎搜索面板（V2.5.2，与贴底全宽主抽屉无缝等宽对齐）：
 *   1) 仅顶部 28dp 圆角 + 柔和微阴影 + 单层细腻高光亮边（移除刺眼外黑线）；
 *   2) 候选应用栏（86dp，OverScroller 横滑 + 长按 185ms 拖出）；
 *   3) 胶囊搜索输入条（48dp，放大镜 + 查询词 + 静态光标 + × + ∨ 收起返回主抽屉）；
 *   4) 4 行全宽键盘（键高 58dp / 行距 6dp / 圆角 9dp；底部增加拇指触达留白，短屏自适应回退；
 *      底排「9键」与「打开」严格等宽对称；26 键不含多余 ∨ 键；顶排 Q–P 长按 300ms 输数字）；
 *   5) 宿主窗口停在系统手势小白条上方，绝不遮挡小白条。
 */
class SearchPanelView(context: Context) : View(context) {

    interface Listener {
        fun onQueryChanged(query: String, t9Mode: Boolean)
        fun onTapApp(app: RootController.RecentApp)
        fun onCollapseToDock()
        fun onKeyboardModeChanged(t9Mode: Boolean)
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
            invalidate()
        }

    var t9Mode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            rebuildKeys(width.toFloat(), height.toFloat())
            invalidate()
        }

    var candidates: List<RootController.RecentApp> = emptyList()
        set(value) {
            val same = field.size == value.size &&
                field.indices.all { field[it].pkg == value[it].pkg && field[it].taskId == value[it].taskId }
            if (same) return
            field = value
            removeCallbacks(longPressRunnable)
            activeCand = -1
            pressedCand = -1
            shortLabelCache.clear()
            scroller.abortAnimation()
            removeCallbacks(flingCandRunnable)
            candOffsetX = 0f
            invalidate()
        }

    var query: String = ""
        private set

    private val appCtx = context.applicationContext
    private val topShadowDp = 12f          // 与 MainDockPanelView 一致的柔和微阴影透明留白
    private val outerRadiusDp = DockTheme.TOP_SHEET_RADIUS_DP        // 与主抽屉严格统一顶部 28dp 双圆角
    private val candHDp = 87f
    private val candTopPadDp = 13f
    private val candSidePadDp = 8f
    private val inputHDp = 48f
    private val kbTopPadDp = 8f
    private val keyRowHDp = 58f
    private val minKeyRowHDp = 42f
    private val keyGapXDp = 6f             // V2.0 tuner: equalGapLocked gapXDp = 6
    private val keyGapYDp = 6f             // V2.0 tuner: equalGapLocked gapYDp = 6
    private val keyCornerRadiusDp = 9f
    private val sideBtnWidthDp = 75f       // V2.0 tuner: sideButtonWidthDp = 75 (9键/打开对称)
    // Keep the full-width sheet anchored; raise the interactive keyboard above the thumb's lowest reach.
    private val kbBottomPadDp = 36f
    private val minKbBottomPadDp = 8f
    private val defaultBottomSafeDp = 24f
    private val minBottomSafeDp = 20f
    private val gesturePillWDp = 134f
    private val gesturePillHDp = 4f

    /** 当宿主窗口已停在系统手势小白条上方时置为 true，避免重复叠加底部安全留白 */
    var windowStopsAboveNavBar: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            rebuildKeys(width.toFloat(), height.toFloat())
            invalidate()
        }

    private var navBottomInsetPx: Int = -1

    private fun bottomSafePx(): Float {
        if (windowStopsAboveNavBar) return dp(4f)
        val raw = if (navBottomInsetPx >= 0) navBottomInsetPx.toFloat() else dp(defaultBottomSafeDp)
        return raw.coerceAtLeast(dp(minBottomSafeDp))
    }

    fun sheetTopPx(): Int = dp(topShadowDp).roundToInt()

    private val candSlotWDp = 68f
    private val candIconDp = 46f

    private data class Key(
        val label: String,
        val sub: String,
        val topHint: String,
        val longCode: String,
        val code: String,
        val rect: RectF,
        val kind: KeyKind
    )

    private enum class KeyKind { NORMAL, FUNC, GO }

    private val keys = ArrayList<Key>(36)
    private val clearRect = RectF()
    private val collapseRect = RectF()
    private val inputPillRect = RectF()
    private val sheetRect = RectF()
    private val hiRect = RectF()
    private val shadowRect = RectF()

    private val localBlur = GlassBlurHelper.LocalBlurRegion()
    private val glassHolder = LiquidGlassEngine.SurfaceShaderHolder()
    private var blurSuppressed = false
    private val shaderCache = GlassBlurHelper.ShaderCache()

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val keyText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val keyBoldText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val queryPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val clipPath = Path()
    private val candidateClip = Path()
    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private var fadeWidth = 0f
    private var fadeForWidth = -1f
    private var leftFade: LinearGradient? = null
    private var rightFade: LinearGradient? = null
    private val borderPath = Path()
    private val tmp = RectF()

    private val shortLabelCache = HashMap<String, String>(64)
    private var invalidatePending = false
    private val invalidateRunnable = Runnable {
        invalidatePending = false
        invalidate()
    }
    private val onIconReady: () -> Unit = { scheduleInvalidate() }

    private enum class Mode { NONE, CAND_SCROLL, DRAG, KEY, INPUT_BTN }

    private val scroller = OverScroller(context)
    private val vc = ViewConfiguration.get(context)
    private val minFlingVel = vc.scaledMinimumFlingVelocity
    private val maxFlingVel = vc.scaledMaximumFlingVelocity
    private val slop = vc.scaledTouchSlop.toFloat().coerceAtLeast(dp(8f))

    private var mode = Mode.NONE
    private var pressedKey: Key? = null
    private var longPressDigitFired = false
    private var pressedInputBtn = ""
    private var activeCand = -1
    private var pressedCand = -1
    private var downX = 0f
    private var edgeSwipeSide = 0 // -1 left, +1 right, 0 none
    private var edgeBackFired = false
    private var downY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startCandOffsetX = 0f
    private var candOffsetX = 0f
    private var velocity: VelocityTracker? = null

    private val longPressDragMs = 185L
    private val longPressDigitMs = 300L

    private val longPressRunnable = Runnable {
        if (mode == Mode.NONE && activeCand in candidates.indices && !QuickShortcuts.isShortcut(candidates[activeCand])) {
            mode = Mode.DRAG
            pressedCand = -1
            invalidate()
            listener?.onDragStart(candidates[activeCand], lastRawX, lastRawY)
        }
    }

    private val longPressDigitRunnable = Runnable {
        val k = pressedKey
        if (mode == Mode.KEY && k != null && k.longCode.isNotEmpty() && query.length < 24) {
            longPressDigitFired = true
            updateQuery(query + k.longCode)
        }
    }

    private val repeatDeleteRunnable = object : Runnable {
        override fun run() {
            if (pressedKey?.code == "BACK" && query.isNotEmpty()) {
                updateQuery(query.dropLast(1))
                postDelayed(this, 75L)
            }
        }
    }

    private val flingCandRunnable = object : Runnable {
        override fun run() {
            if (mode != Mode.NONE) {
                scroller.abortAnimation()
                return
            }
            if (scroller.computeScrollOffset()) {
                val max = candMaxOffsetX()
                candOffsetX = scroller.currX.toFloat().coerceIn(0f, max)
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

    fun setBlurSuppressed(suppressed: Boolean) {
        if (blurSuppressed == suppressed) return
        blurSuppressed = suppressed
        localBlur.setSuppressed(suppressed)
        invalidate()
    }

    private fun scheduleInvalidate() {
        if (invalidatePending) return
        invalidatePending = true
        postOnAnimation(invalidateRunnable)
    }

    fun clearQuery(notify: Boolean = true) {
        if (query.isEmpty()) {
            if (notify) listener?.onQueryChanged("", t9Mode)
            return
        }
        query = ""
        scroller.abortAnimation()
        removeCallbacks(flingCandRunnable)
        candOffsetX = 0f
        if (notify) listener?.onQueryChanged("", t9Mode)
        invalidate()
    }

    private fun updateQuery(next: String) {
        if (query == next) return
        query = next
        scroller.abortAnimation()
        removeCallbacks(flingCandRunnable)
        candOffsetX = 0f
        listener?.onQueryChanged(query, t9Mode)
        invalidate()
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
            rebuildKeys(width.toFloat(), height.toFloat())
            invalidate()
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        localBlur.attach(this)
        requestApplyInsets()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screenW = resources.displayMetrics.widthPixels
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            screenW
        } else {
            MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(screenW)
        }
        val density = resources.displayMetrics.density
        val sheetH = SearchKeyboardLayout.sheetHeightPx(
            displayHeightPx = resources.displayMetrics.heightPixels.toFloat(),
            density = density,
            safeBottomPx = bottomSafePx(),
            fixedHeaderDp = candHDp + inputHDp + kbTopPadDp,
            gapDp = keyGapYDp,
            targetRowDp = keyRowHDp,
            minRowDp = minKeyRowHDp,
            targetBottomDp = kbBottomPadDp,
            minBottomDp = minKbBottomPadDp,
            shadowDp = topShadowDp
        )
        setMeasuredDimension(w, sheetH.roundToInt() + dp(topShadowDp).roundToInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shortLabelCache.clear()
        candOffsetX = candOffsetX.coerceIn(0f, candMaxOffsetX())
        val sTop = dp(topShadowDp).coerceAtMost((h * 0.15f).coerceAtLeast(0f))
        sheetRect.set(0f, sTop, w.toFloat(), h.toFloat())
        rebuildInputRects(w.toFloat(), sTop)
        rebuildKeys(w.toFloat(), h.toFloat(), sTop)
    }

    private fun rebuildInputRects(w: Float, sTop: Float) {
        val top = sTop + dp(candHDp) + dp(4f)
        val bottom = sTop + dp(candHDp + inputHDp) - dp(4f)
        val side = dp(12f)
        inputPillRect.set(side, top, w - side, bottom)

        val collapseW = dp(40f)
        collapseRect.set(inputPillRect.right - collapseW - dp(2f), top, inputPillRect.right, bottom)

        val clearW = dp(32f)
        clearRect.set(collapseRect.left - clearW - dp(2f), top, collapseRect.left - dp(2f), bottom)
    }

    private fun rebuildKeys(w: Float, h: Float, sTop: Float = sheetRect.top) {
        keys.clear()
        if (w <= 0f || h <= 0f) return

        val startY = sTop + dp(candHDp + inputHDp + kbTopPadDp)
        val gapY = dp(keyGapYDp)
        val rowH = SearchKeyboardLayout.rowHeightPx(
            availablePx = h - startY - bottomSafePx(),
            density = resources.displayMetrics.density,
            gapDp = keyGapYDp,
            targetRowDp = keyRowHDp,
            targetBottomDp = kbBottomPadDp,
            minBottomDp = minKbBottomPadDp
        )
        if (rowH <= 0f) return

        if (!t9Mode) {
            val padX = dp(8.2f) // 411.4dp K60 下：10*34.1 + 9*6 + 2*8.2 = 411.4dp
            val gapX = dp(keyGapXDp)
            val usableW = w - padX * 2f

            val row0 = arrayOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P")
            val digits = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
            val kw0 = (usableW - gapX * 9f) / 10f
            for (i in row0.indices) {
                val x = padX + i * (kw0 + gapX)
                keys.add(
                    Key(
                        label = row0[i],
                        sub = "",
                        topHint = digits[i],
                        longCode = digits[i],
                        code = row0[i].lowercase(),
                        rect = RectF(x, startY, x + kw0, startY + rowH),
                        kind = KeyKind.NORMAL
                    )
                )
            }

            val row1 = arrayOf("A", "S", "D", "F", "G", "H", "J", "K", "L")
            val r1W = kw0 * 9f + gapX * 8f
            val r1Start = (w - r1W) / 2f
            val y1 = startY + rowH + gapY
            for (i in row1.indices) {
                val x = r1Start + i * (kw0 + gapX)
                keys.add(Key(row1[i], "", "", "", row1[i].lowercase(), RectF(x, y1, x + kw0, y1 + rowH), KeyKind.NORMAL))
            }

            val y2 = y1 + rowH + gapY
            val r2TotalW = 1.42f + 7f + 1.42f
            val unitW2 = (usableW - gapX * 8f) / r2TotalW
            val funcW2 = unitW2 * 1.42f

            var cx = padX
            keys.add(Key("清空", "", "", "", "CLEAR", RectF(cx, y2, cx + funcW2, y2 + rowH), KeyKind.FUNC))
            cx += funcW2 + gapX

            val row2 = arrayOf("Z", "X", "C", "V", "B", "N", "M")
            for (ch in row2) {
                keys.add(Key(ch, "", "", "", ch.lowercase(), RectF(cx, y2, cx + unitW2, y2 + rowH), KeyKind.NORMAL))
                cx += unitW2 + gapX
            }
            keys.add(Key("⌫", "", "", "", "BACK", RectF(cx, y2, w - padX, y2 + rowH), KeyKind.FUNC))

            // V2.0 tuner：严格对称底排 9键(75dp) | 空格(233dp) | 打开(75dp)，不含多余 ∨ 键
            val y3 = y2 + rowH + gapY
            val availBottomW = usableW - gapX * 2f
            val wSide = dp(sideBtnWidthDp).coerceAtMost(availBottomW * 0.24f)
            val wSpace = (availBottomW - wSide * 2f).coerceAtLeast(0f)
            cx = padX

            keys.add(Key("9键", "", "", "", "MODE_T9", RectF(cx, y3, cx + wSide, y3 + rowH), KeyKind.FUNC))
            cx += wSide + gapX

            keys.add(Key("空格", "", "", "", "SPACE", RectF(cx, y3, cx + wSpace, y3 + rowH), KeyKind.NORMAL))
            cx += wSpace + gapX

            keys.add(Key("打开", "", "", "", "GO", RectF(cx, y3, w - padX, y3 + rowH), KeyKind.GO))
        } else {
            val padX = dp(8f)
            val gapX = dp(6f)
            val kw = (w - padX * 2f - gapX * 3f) / 4f
            val defs = arrayOf(
                arrayOf(
                    Triple("1", "", "1"),
                    Triple("2", "ABC", "2"),
                    Triple("3", "DEF", "3"),
                    Triple("⌫", "", "BACK")
                ),
                arrayOf(
                    Triple("4", "GHI", "4"),
                    Triple("5", "JKL", "5"),
                    Triple("6", "MNO", "6"),
                    Triple("清空", "", "CLEAR")
                ),
                arrayOf(
                    Triple("7", "PQRS", "7"),
                    Triple("8", "TUV", "8"),
                    Triple("9", "WXYZ", "9"),
                    Triple("∨", "", "COLLAPSE")
                ),
                arrayOf(
                    Triple("26键", "", "MODE_26"),
                    Triple("0", "", "0"),
                    Triple("空格", "", "SPACE"),
                    Triple("打开", "", "GO")
                )
            )
            for (r in defs.indices) {
                val y = startY + r * (rowH + gapY)
                for (c in defs[r].indices) {
                    val x = padX + c * (kw + gapX)
                    val (lbl, sub, code) = defs[r][c]
                    val kind = when {
                        code == "GO" -> KeyKind.GO
                        c == 3 || code == "MODE_26" -> KeyKind.FUNC
                        else -> KeyKind.NORMAL
                    }
                    keys.add(Key(lbl, sub, "", "", code, RectF(x, y, x + kw, y + rowH), kind))
                }
            }
        }
    }

    private fun candOriginX(): Float = SearchCandidateLayout.origin(width.toFloat(), candidates.size, dp(candSlotWDp), dp(candSidePadDp))
    private fun candMaxOffsetX(): Float = SearchCandidateLayout.maxOffset(width.toFloat(), candidates.size, dp(candSlotWDp), dp(candSidePadDp))
    private fun ensureCandidateFade(w: Float) {
        val next = dp(candSidePadDp).coerceAtMost(w / 2f)
        if (fadeForWidth == w && fadeWidth == next) return
        fadeForWidth = w
        fadeWidth = next
        if (fadeWidth <= 0f) return
        leftFade = LinearGradient(0f, 0f, fadeWidth, 0f, 0x00FFFFFF, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP)
        rightFade = LinearGradient(w - fadeWidth, 0f, w, 0f, 0xFFFFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (keys.isEmpty() && width > 0 && height > 0) {
            val sTop = dp(topShadowDp).coerceAtMost((height * 0.15f).coerceAtLeast(0f))
            sheetRect.set(0f, sTop, width.toFloat(), height.toFloat())
            rebuildInputRects(width.toFloat(), sTop)
            rebuildKeys(width.toFloat(), height.toFloat(), sTop)
        }
        val p = palette
        val spec = p.searchSurface
        val w = width.toFloat()
        val density = resources.displayMetrics.density
        val topR = dp(outerRadiusDp)

        // 1) 顶部柔和外阴影
        if (!blurSuppressed) {
            GlassBlurHelper.drawTopSheetShadow(
                canvas = canvas,
                sheetRect = sheetRect,
                topRadiusPx = topR,
                shadowHeightPx = dp(topShadowDp),
                peakAlpha = spec.topShadowAlpha,
                fillPaint = bg,
                clipPath = clipPath,
                shaderCache = shaderCache
            )
        }

        // 2) 全宽底板（双引擎：引擎 B 液态玻璃折射 / 引擎 A 实时局部模糊 / 100% 不透明固态）
        GlassBlurHelper.drawSheetSurface(
            view = this,
            canvas = canvas,
            sheetRect = sheetRect,
            topRadiusPx = topR,
            spec = spec,
            blurRegion = localBlur,
            glassHolder = glassHolder,
            fillPaint = bg,
            clipPath = clipPath,
            shaderCache = shaderCache,
            density = density,
            suppressed = blurSuppressed
        )

        drawCandidates(canvas, p, w, sheetRect.top)
        drawInputBar(canvas, p)
        drawKeyboard(canvas, p)

        // V2.5.2: 已移除底部装饰小白条

        // 3) 顶部单层细腻高光亮边（与主抽屉风格严格统一）
        GlassBlurHelper.drawTopSheetDoubleBorder(
            canvas = canvas,
            sheetRect = sheetRect,
            topRadiusPx = topR,
            spec = spec,
            strokePaint = stroke,
            borderPath = borderPath,
            density = density
        )
    }

    private fun drawCandidates(canvas: Canvas, p: DockTheme.Palette, w: Float, sTop: Float) {
        val candH = dp(candHDp)
        val candBottom = sTop + candH
        if (candidates.isEmpty()) {
            labelPaint.clearShadowLayer()
            labelPaint.color = p.textMuted
            labelPaint.textSize = sp(13f)
            val fm = labelPaint.fontMetrics
            val text = if (query.isEmpty()) "暂无最近应用" else "未找到匹配应用"
            canvas.drawText(text, w / 2f, sTop + candH / 2f - (fm.ascent + fm.descent) / 2f, labelPaint)
            return
        }

        val slotW = dp(candSlotWDp)
        val iconSz = dp(candIconDp)
        val iconR = dp(12f)
        val textMaxW = slotW - dp(6f)
        labelPaint.textSize = sp(10.5f)
        if (p.searchSurface.needsTextShadow) {
            labelPaint.setShadowLayer(dp(2f), 0f, dp(0.7f), p.searchSurface.textShadowColor)
        } else {
            labelPaint.clearShadowLayer()
        }
        val fm = labelPaint.fontMetrics

        val origin = candOriginX()
        val r = dp(outerRadiusDp).coerceAtMost(minOf(w / 2f, sheetRect.height()))
        candidateClip.reset()
        candidateClip.addRoundRect(0f, sTop, w, sheetRect.bottom + r, r, r, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(candidateClip)
        canvas.clipRect(0f, sTop, w, candBottom)
        // Fixed narrow alpha fades apply only to the candidate layer, never the glass.
        // The original 8dp end gutters keep the first and last resting items intact.
        ensureCandidateFade(w)
        val layer = if (candMaxOffsetX() > 0f && fadeWidth > 0f) canvas.saveLayer(0f, sTop, w, candBottom, null) else -1
        val startIdx = ((candOffsetX - origin) / slotW).toInt().coerceAtLeast(0)
        val endIdx = (((candOffsetX + w - origin) / slotW).toInt() + 1).coerceAtMost(candidates.lastIndex)

        for (i in startIdx..endIdx) {
            val left = origin + i * slotW - candOffsetX
            val right = left + slotW
            if (right < -dp(4f)) continue
            if (left > w + dp(4f)) break

            val app = candidates[i]
            val cx = (left + right) / 2f
            val iconLeft = cx - iconSz / 2f
            val iconTop = sTop + dp(candTopPadDp)
            tmp.set(iconLeft, iconTop, iconLeft + iconSz, iconTop + iconSz)

            val isFirstMatch = query.isNotEmpty() && i == 0
            if (i == pressedCand || isFirstMatch) {
                bg.shader = null
                bg.color = if (i == pressedCand) p.pressedBg else p.accentBg
                hiRect.set(tmp.left - dp(4f), tmp.top - dp(4f), tmp.right + dp(4f), tmp.bottom + dp(4f))
                canvas.drawRoundRect(hiRect, iconR + dp(3f), iconR + dp(3f), bg)
                if (isFirstMatch) {
                    stroke.shader = null
                    stroke.color = p.accent
                    stroke.strokeWidth = dp(1.5f)
                    canvas.drawRoundRect(hiRect, iconR + dp(3f), iconR + dp(3f), stroke)
                }
            }

            val bmp = IconBitmapCache.get(app.pkg)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, tmp, bmpPaint)
            } else {
                bg.shader = null
                bg.color = p.iconFallbackBg
                canvas.drawRoundRect(tmp, iconR, iconR, bg)
                labelPaint.color = p.textSecondary
                canvas.drawText(
                    app.label.take(1),
                    tmp.centerX(),
                    tmp.centerY() - (fm.ascent + fm.descent) / 2f,
                    labelPaint
                )
                IconBitmapCache.request(appCtx, app.pkg, app.icon, onIconReady)
            }

            labelPaint.color = if (isFirstMatch) p.accent else p.textPrimary
            val shortName = shortLabelCache.getOrPut(app.pkg) {
                TextUtils.ellipsize(app.label, labelPaint, textMaxW, TextUtils.TruncateAt.END).toString()
            }
            canvas.drawText(shortName, cx, tmp.bottom + dp(4f) - fm.ascent, labelPaint)
        }

        if (layer >= 0) {
            fadePaint.shader = leftFade
            canvas.drawRect(0f, sTop, fadeWidth, candBottom, fadePaint)
            fadePaint.shader = rightFade
            canvas.drawRect(w - fadeWidth, sTop, w, candBottom, fadePaint)
            fadePaint.shader = null
            canvas.restoreToCount(layer)
        }
        canvas.restoreToCount(saved)
        labelPaint.clearShadowLayer()

        val prefEnd = (endIdx + 4).coerceAtMost(candidates.lastIndex)
        for (i in (endIdx + 1)..prefEnd) {
            val a = candidates[i]
            if (IconBitmapCache.get(a.pkg) == null) {
                IconBitmapCache.request(appCtx, a.pkg, a.icon, null)
            }
        }
    }

    private fun drawInputBar(canvas: Canvas, p: DockTheme.Palette) {
        val r = inputPillRect.height() / 2f
        bg.shader = null
        bg.color = p.inputBg
        canvas.drawRoundRect(inputPillRect, r, r, bg)

        // 双层清晰细线描边（外层深色极细 + 内层精致高光）
        val outerStroke = p.searchSurface.outerHairlineColor
        if (outerStroke != 0) {
            stroke.shader = null
            stroke.color = outerStroke
            stroke.strokeWidth = dp(0.75f)
            val inset = dp(0.375f)
            canvas.drawRoundRect(
                inputPillRect.left + inset, inputPillRect.top + inset,
                inputPillRect.right - inset, inputPillRect.bottom - inset,
                (r - inset).coerceAtLeast(0f), (r - inset).coerceAtLeast(0f), stroke
            )
        }
        stroke.shader = null
        stroke.color = if (p.searchSurface.isGlassLike) p.searchSurface.strokeTopColor else p.panelStroke
        stroke.strokeWidth = dp(0.85f)
        val innerInset = dp(0.75f + 0.425f)
        canvas.drawRoundRect(
            inputPillRect.left + innerInset, inputPillRect.top + innerInset,
            inputPillRect.right - innerInset, inputPillRect.bottom - innerInset,
            (r - innerInset).coerceAtLeast(0f), (r - innerInset).coerceAtLeast(0f), stroke
        )

        val cy = inputPillRect.centerY()
        val mcx = inputPillRect.left + dp(18f)
        val mcy = cy - dp(1f)
        val mr = dp(5f)
        linePaint.color = p.textSecondary
        linePaint.strokeWidth = dp(1.7f)
        canvas.drawCircle(mcx, mcy, mr, linePaint)
        canvas.drawLine(mcx + mr * 0.72f, mcy + mr * 0.72f, mcx + dp(8f), mcy + dp(8f), linePaint)

        queryPaint.textSize = sp(14.5f)
        val fm = queryPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        val tx = inputPillRect.left + dp(34f)
        val maxTextW = (if (query.isNotEmpty()) clearRect.left else collapseRect.left) - tx - dp(6f)
        if (query.isEmpty()) {
            queryPaint.color = p.textMuted
            canvas.drawText(
                if (t9Mode) "输入数字搜应用…" else "输入拼音搜应用（长按顶排输数字）",
                tx, textY, queryPaint
            )
            bg.color = p.accent
            canvas.drawRect(tx, cy - dp(8.5f), tx + dp(1.8f), cy + dp(8.5f), bg)
        } else {
            queryPaint.color = p.textPrimary
            val shown = TextUtils.ellipsize(
                query, queryPaint, maxTextW.coerceAtLeast(10f), TextUtils.TruncateAt.START
            ).toString()
            canvas.drawText(shown, tx, textY, queryPaint)
            val caretX = (tx + queryPaint.measureText(shown) + dp(2f)).coerceAtMost(tx + maxTextW)
            bg.color = p.accent
            canvas.drawRect(caretX, cy - dp(8.5f), caretX + dp(1.8f), cy + dp(8.5f), bg)
        }

        if (query.isNotEmpty()) {
            val ccx = clearRect.centerX()
            val cr = dp(4.5f)
            linePaint.color = if (pressedInputBtn == "CLEAR") p.textPrimary else p.textSecondary
            linePaint.strokeWidth = dp(1.8f)
            canvas.drawLine(ccx - cr, cy - cr, ccx + cr, cy + cr, linePaint)
            canvas.drawLine(ccx + cr, cy - cr, ccx - cr, cy + cr, linePaint)
        }

        val vx = collapseRect.centerX() - dp(1f)
        val vw = dp(5.5f)
        val vh = dp(3.5f)
        linePaint.color = if (pressedInputBtn == "COLLAPSE") p.accent else p.textSecondary
        linePaint.strokeWidth = dp(2f)
        canvas.drawLine(vx - vw, cy - vh * 0.6f, vx, cy + vh, linePaint)
        canvas.drawLine(vx, cy + vh, vx + vw, cy - vh * 0.6f, linePaint)
    }

    private fun drawKeyboard(canvas: Canvas, p: DockTheme.Palette) {
        val kr = dp(keyCornerRadiusDp)
        val glass = p.searchSurface.style != DockTheme.STYLE_SOLID
        val shadowOffset = dp(if (glass) 0.8f else 1.4f)
        val canGo = candidates.isNotEmpty()
        val readableHint = if (glass) {
            if (p.isDark) 0xFFE9F1FD.toInt() else 0xFF28303C.toInt()
        } else p.textSecondary
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = dp(if (glass) 0.65f else 0.8f)

        for (k in keys) {
            val isDown = pressedKey === k

            if (!isDown) {
                bg.shader = null
                bg.color = p.keyShadow
                shadowRect.set(k.rect.left, k.rect.top + shadowOffset, k.rect.right, k.rect.bottom + shadowOffset)
                canvas.drawRoundRect(shadowRect, kr, kr, bg)
            }

            bg.shader = null
            bg.color = when {
                k.kind == KeyKind.GO -> when {
                    !canGo -> p.goBtnDisabledBg
                    isDown && glass -> if (p.isDark) 0xE035699F.toInt() else 0xED20529B.toInt()
                    isDown -> if (p.isDark) 0xFF35699F.toInt() else 0xFF20529B.toInt()
                    glass -> if (p.isDark) 0xC22A5D9C.toInt() else 0xE02A63B9.toInt()
                    else -> p.accent
                }
                isDown -> p.keyPressedBg
                k.kind == KeyKind.FUNC -> p.keyFuncBg
                else -> p.keyBg
            }
            canvas.drawRoundRect(k.rect, kr, kr, bg)

            if (k.kind != KeyKind.GO || !canGo) {
                stroke.color = if (isDown && glass) p.searchSurface.strokeTopColor else p.keyStroke
                canvas.drawRoundRect(k.rect, kr, kr, stroke)
            }
            if (glass && !isDown) {
                // A restrained top glint, not a second opaque border or per-key blur pass.
                linePaint.color = if (p.isDark) 0x26FFFFFF else 0x65FFFFFF
                linePaint.strokeWidth = dp(0.6f)
                val left = k.rect.left + kr
                val right = k.rect.right - kr
                if (right > left) {
                    canvas.drawLine(left, k.rect.top + dp(0.8f), right, k.rect.top + dp(0.8f), linePaint)
                }
            }

            if (k.topHint.isNotEmpty()) {
                subText.color = if (glass) readableHint else p.textMuted
                subText.textSize = sp(8.5f)
                val fmh = subText.fontMetrics
                canvas.drawText(
                    k.topHint,
                    k.rect.centerX(),
                    k.rect.top + dp(3f) - fmh.ascent,
                    subText
                )
                keyText.color = p.textPrimary
                keyText.textSize = sp(18f)
                val fm = keyText.fontMetrics
                canvas.drawText(
                    k.label,
                    k.rect.centerX(),
                    k.rect.centerY() + dp(4f) - (fm.ascent + fm.descent) / 2f,
                    keyText
                )
            } else if (k.sub.isNotEmpty()) {
                keyText.color = p.textPrimary
                keyText.textSize = sp(19f)
                val fm = keyText.fontMetrics
                canvas.drawText(
                    k.label,
                    k.rect.centerX(),
                    k.rect.centerY() - dp(6f) - (fm.ascent + fm.descent) / 2f,
                    keyText
                )
                subText.color = readableHint
                subText.textSize = sp(9.5f)
                val fms = subText.fontMetrics
                canvas.drawText(
                    k.sub,
                    k.rect.centerX(),
                    k.rect.centerY() + dp(11f) - (fms.ascent + fms.descent) / 2f,
                    subText
                )
            } else if (k.kind == KeyKind.GO) {
                keyBoldText.color = if (canGo) 0xFFFFFFFF.toInt() else p.textMuted
                keyBoldText.textSize = sp(14.5f)
                val fm = keyBoldText.fontMetrics
                canvas.drawText(
                    k.label,
                    k.rect.centerX(),
                    k.rect.centerY() - (fm.ascent + fm.descent) / 2f,
                    keyBoldText
                )
            } else {
                keyText.color = if (k.code == "SPACE") readableHint else p.textPrimary
                keyText.textSize = when {
                    k.code == "BACK" -> sp(18f)
                    k.code == "COLLAPSE" -> sp(17f)
                    k.code == "SPACE" -> sp(13f)
                    k.kind == KeyKind.FUNC -> sp(13.5f)
                    t9Mode -> sp(20f)
                    else -> sp(18.5f)
                }
                val fm = keyText.fontMetrics
                canvas.drawText(
                    k.label,
                    k.rect.centerX(),
                    k.rect.centerY() - (fm.ascent + fm.descent) / 2f,
                    keyText
                )
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val sTop = sheetRect.top
        val candBottom = sTop + dp(candHDp)
        val inputBottom = sTop + dp(candHDp + inputHDp)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.y < sTop) return false
                onUserInteraction?.invoke()
                removeCallbacks(longPressRunnable)
                removeCallbacks(longPressDigitRunnable)
                removeCallbacks(repeatDeleteRunnable)
                removeCallbacks(flingCandRunnable)
                if (!scroller.isFinished) scroller.abortAnimation()
                downX = e.x
                downY = e.y
                lastRawX = e.rawX
                lastRawY = e.rawY
                edgeBackFired = false
                val edgeZone = dp(22f)
                edgeSwipeSide = when {
                    e.x <= edgeZone -> -1
                    e.x >= width - edgeZone -> 1
                    else -> 0
                }
                mode = Mode.NONE
                pressedKey = null
                longPressDigitFired = false
                pressedInputBtn = ""

                if (e.y < candBottom) {
                    startCandOffsetX = candOffsetX
                    activeCand = candIndexAt(e.x)
                    pressedCand = activeCand
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                    if (activeCand >= 0) postDelayed(longPressRunnable, longPressDragMs)
                    invalidate()
                } else if (e.y < inputBottom) {
                    mode = Mode.INPUT_BTN
                    pressedInputBtn = hitInputBtn(e.x, e.y)
                    invalidate()
                } else {
                    val k = keyAt(e.x, e.y)
                    if (k != null) {
                        mode = Mode.KEY
                        pressedKey = k
                        if (k.code == "BACK" && query.isNotEmpty()) {
                            updateQuery(query.dropLast(1))
                            postDelayed(repeatDeleteRunnable, 380L)
                        } else if (k.longCode.isNotEmpty()) {
                            postDelayed(longPressDigitRunnable, longPressDigitMs)
                        }
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                lastRawX = e.rawX
                lastRawY = e.rawY
                val dx = e.x - downX
                val dy = e.y - downY
                if (edgeBackFired) return true
                if (edgeSwipeSide != 0 && mode != Mode.DRAG) {
                    val inward = (edgeSwipeSide == -1 && dx > dp(34f)) ||
                        (edgeSwipeSide == 1 && dx < -dp(34f))
                    if (inward && abs(dx) > abs(dy) * 1.35f) {
                        edgeBackFired = true
                        edgeSwipeSide = 0
                        removeCallbacks(longPressRunnable)
                        removeCallbacks(longPressDigitRunnable)
                        removeCallbacks(repeatDeleteRunnable)
                        removeCallbacks(flingCandRunnable)
                        if (!scroller.isFinished) scroller.abortAnimation()
                        pressedKey = null
                        pressedInputBtn = ""
                        pressedCand = -1
                        mode = Mode.NONE
                        invalidate()
                        onBackGesture?.invoke()
                        return true
                    }
                }
                when (mode) {
                    Mode.NONE -> {
                        if (e.y < candBottom) {
                            velocity?.addMovement(e)
                            if (hypot(dx, dy) > slop * 0.7f) removeCallbacks(longPressRunnable)
                            if (abs(dx) > slop && abs(dx) >= abs(dy) && candMaxOffsetX() > 0f) {
                                mode = Mode.CAND_SCROLL
                                downX = e.x
                                startCandOffsetX = candOffsetX
                                pressedCand = -1
                                invalidate()
                            }
                        }
                    }
                    Mode.CAND_SCROLL -> {
                        velocity?.addMovement(e)
                        candOffsetX = (startCandOffsetX - (e.x - downX)).coerceIn(0f, candMaxOffsetX())
                        invalidate()
                    }
                    Mode.DRAG -> listener?.onDragMove(e.rawX, e.rawY)
                    Mode.KEY -> {
                        val cur = pressedKey
                        val now = keyAt(e.x, e.y)
                        if (cur != null && cur.code == "BACK") {
                            if (now !== cur) {
                                removeCallbacks(repeatDeleteRunnable)
                                pressedKey = null
                                invalidate()
                            }
                        } else if (cur != null && now !== cur) {
                            removeCallbacks(longPressDigitRunnable)
                            if (!longPressDigitFired) {
                                pressedKey = now
                                if (now != null && now.longCode.isNotEmpty()) {
                                    postDelayed(longPressDigitRunnable, longPressDigitMs)
                                }
                                invalidate()
                            }
                        }
                    }
                    Mode.INPUT_BTN -> {
                        val now = hitInputBtn(e.x, e.y)
                        if (now != pressedInputBtn) {
                            pressedInputBtn = now
                            invalidate()
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (edgeBackFired) { edgeBackFired = false; return true }
                edgeSwipeSide = 0
                onUserInteraction?.invoke()
                removeCallbacks(longPressRunnable)
                removeCallbacks(longPressDigitRunnable)
                removeCallbacks(repeatDeleteRunnable)
                when (mode) {
                    Mode.CAND_SCROLL -> {
                        velocity?.addMovement(e)
                        velocity?.computeCurrentVelocity(1000, maxFlingVel.toFloat())
                        val vx = (velocity?.xVelocity ?: 0f).roundToInt()
                        val max = candMaxOffsetX().roundToInt()
                        if (max > 0 && abs(vx) >= minFlingVel) {
                            scroller.fling(candOffsetX.roundToInt(), 0, -vx, 0, 0, max, 0, 0)
                            postOnAnimation(flingCandRunnable)
                        }
                    }
                    Mode.DRAG -> listener?.onDragEnd(e.rawX, e.rawY)
                    Mode.INPUT_BTN -> {
                        val hit = hitInputBtn(e.x, e.y)
                        if (hit.isNotEmpty() && hit == pressedInputBtn) {
                            performClick()
                            when (hit) {
                                "CLEAR" -> clearQuery(true)
                                "COLLAPSE" -> listener?.onCollapseToDock()
                            }
                        }
                    }
                    Mode.KEY -> {
                        val k = pressedKey
                        if (k != null && k.code != "BACK" && !longPressDigitFired) {
                            performClick()
                            when (k.code) {
                                "MODE_T9" -> {
                                    t9Mode = true
                                    listener?.onKeyboardModeChanged(true)
                                    listener?.onQueryChanged(query, true)
                                }
                                "MODE_26" -> {
                                    t9Mode = false
                                    listener?.onKeyboardModeChanged(false)
                                    listener?.onQueryChanged(query, false)
                                }
                                "CLEAR" -> clearQuery(true)
                                "COLLAPSE" -> listener?.onCollapseToDock()
                                "GO" -> candidates.firstOrNull()?.let { listener?.onTapApp(it) }
                                "SPACE" -> if (query.isNotEmpty() && !query.endsWith(" ") && query.length < 24) {
                                    updateQuery("$query ")
                                }
                                else -> if (query.length < 24) updateQuery(query + k.code)
                            }
                        }
                    }
                    Mode.NONE -> {
                        val idx = candIndexAt(e.x)
                        if (e.y >= sTop && e.y < candBottom && idx >= 0 && idx == activeCand) {
                            performClick()
                            listener?.onTapApp(candidates[idx])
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
                removeCallbacks(longPressDigitRunnable)
                removeCallbacks(repeatDeleteRunnable)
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
        pressedKey = null
        longPressDigitFired = false
        pressedInputBtn = ""
        activeCand = -1
        pressedCand = -1
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    private fun hitInputBtn(x: Float, y: Float): String = when {
        collapseRect.contains(x, y) -> "COLLAPSE"
        query.isNotEmpty() && clearRect.contains(x, y) -> "CLEAR"
        else -> ""
    }

    private fun keyAt(x: Float, y: Float): Key? {
        for (k in keys) {
            if (k.rect.contains(x, y)) return k
        }
        return null
    }

    private fun candIndexAt(x: Float): Int {
        return SearchCandidateLayout.indexAt(x, width.toFloat(), candidates.size, dp(candSlotWDp), dp(candSidePadDp), candOffsetX)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(longPressDigitRunnable)
        removeCallbacks(repeatDeleteRunnable)
        removeCallbacks(invalidateRunnable)
        removeCallbacks(flingCandRunnable)
        scroller.abortAnimation()
        invalidatePending = false
        velocity?.recycle()
        velocity = null
        localBlur.release()
        glassHolder.release()
        blurSuppressed = false
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
