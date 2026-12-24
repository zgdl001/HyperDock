package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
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
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 全宽底部搜索面板（V1.5.5）：
 *   1) 候选应用栏（86dp，位于输入条上方，原生 OverScroller 横滑；未输入显示最近应用，输入后显示全机匹配）
 *   2) 搜索输入条（44dp，放大镜 + 查询词 + × + [打开] + ∨ 返回常规 Dock）
 *   3) 全宽键盘区（196dp，默认 26 键 QWERTY，左下切 9 键 T9，退格支持长按连删）
 *   4) 底部安全留白（24dp）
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
    /** 保留兼容旧接线；实际绘制走异步 IconBitmapCache。 */
    var iconLoader: ((String) -> Drawable?)? = null

    var palette: DockTheme.Palette = DockTheme.DARK
        set(value) {
            field = value
            invalidate()
        }

    var t9Mode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            rebuildKeys(width.toFloat())
            invalidate()
        }

    var candidates: List<RootController.RecentApp> = emptyList()
        set(value) {
            val same = field.size == value.size &&
                field.indices.all { field[it].pkg == value[it].pkg && field[it].taskId == value[it].taskId }
            if (same) return
            field = value
            shortLabelCache.clear()
            scroller.abortAnimation()
            removeCallbacks(flingCandRunnable)
            candOffsetX = 0f
            invalidate()
        }

    var query: String = ""
        private set

    private val appCtx = context.applicationContext
    private val candHDp = 86f
    private val inputHDp = 44f
    private val kbHDp = 196f
    private val bottomSafeDp = 24f

    private val candSlotWDp = 68f
    private val candIconDp = 46f

    private data class Key(
        val label: String,
        val sub: String,
        val code: String,
        val rect: RectF,
        val isFunc: Boolean
    )

    private val keys = ArrayList<Key>(32)
    private val clearRect = RectF()
    private val goRect = RectF()
    private val collapseRect = RectF()
    private val inputPillRect = RectF()
    private val panelClipRect = RectF()
    private val hiRect = RectF()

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
    private val subText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val queryPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val clipPath = Path()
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
    private var pressedInputBtn = ""
    private var activeCand = -1
    private var pressedCand = -1
    private var downX = 0f
    private var downY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startCandOffsetX = 0f
    private var candOffsetX = 0f
    private var velocity: VelocityTracker? = null

    private val longPressMs = 185L

    private val longPressRunnable = Runnable {
        if (mode == Mode.NONE && activeCand in candidates.indices) {
            mode = Mode.DRAG
            pressedCand = -1
            invalidate()
            listener?.onDragStart(candidates[activeCand], lastRawX, lastRawY)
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

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            resources.displayMetrics.widthPixels
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val h = dp(candHDp + inputHDp + kbHDp + bottomSafeDp).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shortLabelCache.clear()
        rebuildInputRects(w.toFloat())
        rebuildKeys(w.toFloat())
    }

    private fun rebuildInputRects(w: Float) {
        val top = dp(candHDp) + dp(4f)
        val bottom = dp(candHDp + inputHDp) - dp(4f)
        val side = dp(10f)
        inputPillRect.set(side, top, w - side, bottom)

        val collapseW = dp(38f)
        collapseRect.set(inputPillRect.right - collapseW - dp(2f), top, inputPillRect.right, bottom)

        val goW = dp(48f)
        val goRight = collapseRect.left - dp(2f)
        goRect.set(goRight - goW, top + dp(4f), goRight, bottom - dp(4f))

        val clearW = dp(28f)
        clearRect.set(goRect.left - clearW - dp(4f), top, goRect.left - dp(2f), bottom)
    }

    private fun rebuildKeys(w: Float) {
        keys.clear()
        if (w <= 0f) return
        val startY = dp(candHDp + inputHDp) + dp(8f)
        val rowH = dp(56f)
        val gapY = dp(6f)

        if (!t9Mode) {
            val padX = dp(4f)
            val gapX = dp(4f)
            val usableW = w - padX * 2f

            val row0 = arrayOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P")
            val kw0 = (usableW - gapX * 9f) / 10f
            for (i in row0.indices) {
                val x = padX + i * (kw0 + gapX)
                keys.add(Key(row0[i], "", row0[i].lowercase(), RectF(x, startY, x + kw0, startY + rowH), false))
            }

            val row1 = arrayOf("A", "S", "D", "F", "G", "H", "J", "K", "L")
            val r1W = kw0 * 9f + gapX * 8f
            val r1Start = (w - r1W) / 2f
            val y1 = startY + rowH + gapY
            for (i in row1.indices) {
                val x = r1Start + i * (kw0 + gapX)
                keys.add(Key(row1[i], "", row1[i].lowercase(), RectF(x, y1, x + kw0, y1 + rowH), false))
            }

            val y2 = y1 + rowH + gapY
            val totalWeight = 1.45f + 7f + 1.45f
            val unitW = (usableW - gapX * 8f) / totalWeight
            val funcW = unitW * 1.45f

            var cx = padX
            keys.add(Key("9键", "", "MODE_T9", RectF(cx, y2, cx + funcW, y2 + rowH), true))
            cx += funcW + gapX

            val row2 = arrayOf("Z", "X", "C", "V", "B", "N", "M")
            for (ch in row2) {
                keys.add(Key(ch, "", ch.lowercase(), RectF(cx, y2, cx + unitW, y2 + rowH), false))
                cx += unitW + gapX
            }
            keys.add(Key("⌫", "", "BACK", RectF(cx, y2, w - padX, y2 + rowH), true))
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
                    Triple("26键", "", "MODE_26")
                )
            )
            for (r in defs.indices) {
                val y = startY + r * (rowH + gapY)
                for (c in defs[r].indices) {
                    val x = padX + c * (kw + gapX)
                    val (lbl, sub, code) = defs[r][c]
                    keys.add(Key(lbl, sub, code, RectF(x, y, x + kw, y + rowH), c == 3))
                }
            }
        }
    }

    private fun candMaxOffsetX(): Float {
        val total = candidates.size * dp(candSlotWDp) + dp(16f)
        return (total - width).coerceAtLeast(0f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (keys.isEmpty() && width > 0) {
            rebuildInputRects(width.toFloat())
            rebuildKeys(width.toFloat())
        }
        val p = palette
        val w = width.toFloat()
        val h = height.toFloat()
        val topR = dp(20f)

        bg.color = p.kbPanelBg
        panelClipRect.set(0f, 0f, w, h + topR)
        clipPath.reset()
        clipPath.addRoundRect(panelClipRect, topR, topR, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(0f, 0f, w, h, bg)
        canvas.restore()

        stroke.color = p.panelStroke
        stroke.strokeWidth = dp(1f)
        canvas.drawLine(topR, 0.5f, w - topR, 0.5f, stroke)

        drawCandidates(canvas, p, w)
        drawInputBar(canvas, p)
        drawKeyboard(canvas, p)
    }

    private fun drawCandidates(canvas: Canvas, p: DockTheme.Palette, w: Float) {
        val candH = dp(candHDp)
        if (candidates.isEmpty()) {
            labelPaint.color = p.textMuted
            labelPaint.textSize = sp(13f)
            val fm = labelPaint.fontMetrics
            val text = if (query.isEmpty()) "暂无最近应用" else "未找到匹配应用"
            canvas.drawText(text, w / 2f, candH / 2f - (fm.ascent + fm.descent) / 2f, labelPaint)
            return
        }

        val slotW = dp(candSlotWDp)
        val iconSz = dp(candIconDp)
        val iconR = dp(12f)
        val textMaxW = slotW - dp(6f)
        labelPaint.textSize = sp(10.5f)
        val fm = labelPaint.fontMetrics

        canvas.save()
        canvas.clipRect(0f, 0f, w, candH)

        val startIdx = ((candOffsetX - dp(8f)) / slotW).toInt().coerceAtLeast(0)
        val endIdx = (((candOffsetX + w) / slotW).toInt() + 1).coerceAtMost(candidates.lastIndex)

        for (i in startIdx..endIdx) {
            val left = dp(8f) + i * slotW - candOffsetX
            val right = left + slotW
            if (right < -dp(4f)) continue
            if (left > w + dp(4f)) break

            val app = candidates[i]
            val cx = (left + right) / 2f
            val iconLeft = cx - iconSz / 2f
            val iconTop = dp(10f)
            tmp.set(iconLeft, iconTop, iconLeft + iconSz, iconTop + iconSz)

            val isFirstMatch = query.isNotEmpty() && i == 0
            if (i == pressedCand || isFirstMatch) {
                bg.color = if (i == pressedCand) p.pressedBg else p.accentBg
                hiRect.set(tmp.left - dp(4f), tmp.top - dp(4f), tmp.right + dp(4f), tmp.bottom + dp(4f))
                canvas.drawRoundRect(hiRect, iconR + dp(3f), iconR + dp(3f), bg)
                if (isFirstMatch) {
                    stroke.color = p.accent
                    stroke.strokeWidth = dp(1.5f)
                    canvas.drawRoundRect(hiRect, iconR + dp(3f), iconR + dp(3f), stroke)
                }
            }

            val bmp = IconBitmapCache.get(app.pkg)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, tmp, bmpPaint)
            } else {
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

        canvas.restore()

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
        bg.color = p.inputBg
        canvas.drawRoundRect(inputPillRect, r, r, bg)
        stroke.color = p.panelStroke
        stroke.strokeWidth = dp(1f)
        canvas.drawRoundRect(inputPillRect, r, r, stroke)

        val cy = inputPillRect.centerY()
        val mcx = inputPillRect.left + dp(18f)
        val mcy = cy - dp(1f)
        val mr = dp(5f)
        linePaint.color = p.textSecondary
        linePaint.strokeWidth = dp(1.7f)
        canvas.drawCircle(mcx, mcy, mr, linePaint)
        canvas.drawLine(mcx + mr * 0.72f, mcy + mr * 0.72f, mcx + dp(8f), mcy + dp(8f), linePaint)

        queryPaint.textSize = sp(14f)
        val fm = queryPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        val tx = inputPillRect.left + dp(34f)
        val maxTextW = (if (query.isNotEmpty()) clearRect.left else goRect.left) - tx - dp(6f)
        if (query.isEmpty()) {
            queryPaint.color = p.textMuted
            canvas.drawText(if (t9Mode) "输入数字搜应用…" else "输入拼音搜应用…", tx, textY, queryPaint)
            bg.color = p.accent
            canvas.drawRect(tx, cy - dp(8f), tx + dp(1.8f), cy + dp(8f), bg)
        } else {
            queryPaint.color = p.textPrimary
            val shown = TextUtils.ellipsize(
                query, queryPaint, maxTextW.coerceAtLeast(10f), TextUtils.TruncateAt.START
            ).toString()
            canvas.drawText(shown, tx, textY, queryPaint)
            val caretX = (tx + queryPaint.measureText(shown) + dp(2f)).coerceAtMost(tx + maxTextW)
            bg.color = p.accent
            canvas.drawRect(caretX, cy - dp(8f), caretX + dp(1.8f), cy + dp(8f), bg)
        }

        if (query.isNotEmpty()) {
            val ccx = clearRect.centerX()
            val cr = dp(4.5f)
            linePaint.color = if (pressedInputBtn == "CLEAR") p.textPrimary else p.textSecondary
            linePaint.strokeWidth = dp(1.8f)
            canvas.drawLine(ccx - cr, cy - cr, ccx + cr, cy + cr, linePaint)
            canvas.drawLine(ccx + cr, cy - cr, ccx - cr, cy + cr, linePaint)
        }

        val canGo = candidates.isNotEmpty()
        bg.color = when {
            !canGo -> p.goBtnDisabledBg
            pressedInputBtn == "GO" -> p.keyPressedBg
            else -> p.accent
        }
        canvas.drawRoundRect(goRect, goRect.height() / 2f, goRect.height() / 2f, bg)
        subText.textSize = sp(11.5f)
        subText.color = if (canGo) 0xFFFFFFFF.toInt() else p.textMuted
        val fmG = subText.fontMetrics
        canvas.drawText("打开", goRect.centerX(), goRect.centerY() - (fmG.ascent + fmG.descent) / 2f, subText)

        val vx = collapseRect.centerX() - dp(2f)
        val vw = dp(5.5f)
        val vh = dp(3.5f)
        linePaint.color = if (pressedInputBtn == "COLLAPSE") p.accent else p.textSecondary
        linePaint.strokeWidth = dp(2f)
        canvas.drawLine(vx - vw, cy - vh * 0.6f, vx, cy + vh, linePaint)
        canvas.drawLine(vx, cy + vh, vx + vw, cy - vh * 0.6f, linePaint)
    }

    private fun drawKeyboard(canvas: Canvas, p: DockTheme.Palette) {
        val kr = dp(7f)
        stroke.color = p.keyStroke
        stroke.strokeWidth = dp(0.8f)

        for (k in keys) {
            val isDown = pressedKey === k
            bg.color = when {
                isDown -> p.keyPressedBg
                k.isFunc -> p.keyFuncBg
                else -> p.keyBg
            }
            canvas.drawRoundRect(k.rect, kr, kr, bg)
            canvas.drawRoundRect(k.rect, kr, kr, stroke)

            if (k.sub.isNotEmpty()) {
                keyText.color = p.textPrimary
                keyText.textSize = sp(19f)
                val fm = keyText.fontMetrics
                canvas.drawText(
                    k.label,
                    k.rect.centerX(),
                    k.rect.centerY() - dp(6f) - (fm.ascent + fm.descent) / 2f,
                    keyText
                )
                subText.color = p.textSecondary
                subText.textSize = sp(9.5f)
                val fms = subText.fontMetrics
                canvas.drawText(
                    k.sub,
                    k.rect.centerX(),
                    k.rect.centerY() + dp(12f) - (fms.ascent + fms.descent) / 2f,
                    subText
                )
            } else {
                keyText.color = p.textPrimary
                keyText.textSize = when {
                    k.code == "BACK" -> sp(18f)
                    k.isFunc -> sp(13f)
                    t9Mode -> sp(20f)
                    else -> sp(18f)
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
        val candBottom = dp(candHDp)
        val inputBottom = dp(candHDp + inputHDp)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressRunnable)
                removeCallbacks(repeatDeleteRunnable)
                removeCallbacks(flingCandRunnable)
                if (!scroller.isFinished) scroller.abortAnimation()
                downX = e.x
                downY = e.y
                lastRawX = e.rawX
                lastRawY = e.rawY
                mode = Mode.NONE
                pressedKey = null
                pressedInputBtn = ""

                if (e.y < candBottom) {
                    startCandOffsetX = candOffsetX
                    activeCand = candIndexAt(e.x)
                    pressedCand = activeCand
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                    if (activeCand >= 0) postDelayed(longPressRunnable, longPressMs)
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
                            pressedKey = now
                            invalidate()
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
                removeCallbacks(longPressRunnable)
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
                                "GO" -> candidates.firstOrNull()?.let { listener?.onTapApp(it) }
                                "COLLAPSE" -> listener?.onCollapseToDock()
                            }
                        }
                    }
                    Mode.KEY -> {
                        val k = pressedKey
                        if (k != null && k.code != "BACK") {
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
                                else -> if (query.length < 24) updateQuery(query + k.code)
                            }
                        }
                    }
                    Mode.NONE -> {
                        val idx = candIndexAt(e.x)
                        if (e.y < candBottom && idx >= 0 && idx == activeCand) {
                            performClick()
                            listener?.onTapApp(candidates[idx])
                        }
                    }
                }
                resetTouch()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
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
        pressedInputBtn = ""
        activeCand = -1
        pressedCand = -1
        velocity?.recycle()
        velocity = null
        invalidate()
    }

    private fun hitInputBtn(x: Float, y: Float): String = when {
        collapseRect.contains(x, y) -> "COLLAPSE"
        goRect.contains(x, y) -> "GO"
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
        if (candidates.isEmpty()) return -1
        val idx = ((x - dp(8f) + candOffsetX) / dp(candSlotWDp)).toInt()
        return if (idx in candidates.indices) idx else -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(repeatDeleteRunnable)
        removeCallbacks(invalidateRunnable)
        removeCallbacks(flingCandRunnable)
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
