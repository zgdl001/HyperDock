package com.hyperdock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 局部硬件实时模糊 + 双引擎光学折射 + 清晰双层描边绘制引擎（V1.8）：
 *  - 彻底废除全屏窗口模糊（FLAG_BLUR_BEHIND / FLAG_DIM_BEHIND），保证抽屉外背景 100% 清晰；
 *  - 引擎 A：AOSP ViewRootImpl.createBackgroundBlurDrawable()（SurfaceFlinger KawaseDualFilterV2 实时模糊）；
 *  - 引擎 B：AGSL RuntimeShader 真实光学折射液态玻璃（LiquidGlassEngine，无底图或低版本自动回退引擎 A）；
 *  - 全系表面支持顶部柔和外阴影 + 双层细线描边（外层深色极细防白底消失 + 内层精致高光亮边）；
 *  - 固态（solid）保证 100% 不透明纯色，零透底、零渗透；
 *  - 120Hz 绘制路径零对象分配（ShaderCache 复用渐变对象）。
 */
object GlassBlurHelper {

    private const val TAG = "HyperDock"
    private val unlockAttempted = AtomicBoolean(false)
    private val firstProbeLogged = AtomicBoolean(false)

    /** 反射方法缓存（首次成功后永久复用，零额外反射查找开销） */
    private object BlurReflection {
        @Volatile var resolved = false
        @Volatile var mGetViewRootImpl: Method? = null
        @Volatile var mCreateBlurDrawable: Method? = null
        @Volatile var mSetBlurRadius: Method? = null
        @Volatile var mSetColor: Method? = null
        @Volatile var mSetCornerRadius1: Method? = null
        @Volatile var mSetCornerRadius4: Method? = null

        fun createFor(view: View): Drawable? {
            if (!view.isAttachedToWindow) return null
            return try {
                val getVri = mGetViewRootImpl ?: findMethod(View::class.java, "getViewRootImpl").also {
                    mGetViewRootImpl = it
                }
                val vri = getVri?.invoke(view) ?: return null
                val create = mCreateBlurDrawable ?: findMethod(
                    vri.javaClass, "createBackgroundBlurDrawable"
                ).also { mCreateBlurDrawable = it }
                val drawable = create?.invoke(vri) as? Drawable ?: return null
                if (!resolved) {
                    val cls = drawable.javaClass
                    mSetBlurRadius = findMethod(cls, "setBlurRadius", Int::class.javaPrimitiveType!!)
                    mSetColor = findMethod(cls, "setColor", Int::class.javaPrimitiveType!!)
                    mSetCornerRadius1 = findMethod(cls, "setCornerRadius", Float::class.javaPrimitiveType!!)
                    mSetCornerRadius4 = findMethod(
                        cls,
                        "setCornerRadius",
                        Float::class.javaPrimitiveType!!,
                        Float::class.javaPrimitiveType!!,
                        Float::class.javaPrimitiveType!!,
                        Float::class.javaPrimitiveType!!
                    )
                    resolved = true
                }
                mSetColor?.invoke(drawable, 0)
                drawable.alpha = 255
                if (firstProbeLogged.compareAndSet(false, true)) {
                    Log.i(
                        TAG,
                        "localBlur created ok=true cls=${drawable.javaClass.simpleName} " +
                            "radiusApi=${mSetBlurRadius != null} corner1=${mSetCornerRadius1 != null} corner4=${mSetCornerRadius4 != null}"
                    )
                }
                drawable
            } catch (t: Throwable) {
                if (firstProbeLogged.compareAndSet(false, true)) {
                    Log.w(TAG, "localBlur failed: ${t.javaClass.simpleName}: ${t.message}", t)
                }
                ensureHiddenApiUnlockedAsync()
                null
            }
        }

        private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
            return try {
                cls.getMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: Throwable) {
                var c: Class<*>? = cls
                while (c != null) {
                    try {
                        return c.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
                    } catch (_: Throwable) {
                        c = c.superclass
                    }
                }
                null
            }
        }
    }

    /** 兜底解锁 Android hidden_api_policy（仅触发一次，重启进程后永久生效） */
    private fun ensureHiddenApiUnlockedAsync() {
        if (!unlockAttempted.compareAndSet(false, true)) return
        Thread({
            try {
                val ok = RootShell.run("settings put global hidden_api_policy 1")
                Log.i(TAG, "localBlur hidden_api_policy unlock attempt -> $ok")
            } catch (t: Throwable) {
                Log.w(TAG, "localBlur hidden_api_policy unlock failed: ${t.javaClass.simpleName}")
            }
        }, "hyperdock-blur-unlock").start()
    }

    /** 单个独立局部模糊区域的生命周期与同步绘制封装 */
    class LocalBlurRegion {
        private var drawable: Drawable? = null
        private var creationFailed = false
        private var suppressed = false
        private var lastRadius = -1
        private var lastL = Int.MIN_VALUE
        private var lastT = Int.MIN_VALUE
        private var lastR = Int.MIN_VALUE
        private var lastB = Int.MIN_VALUE
        private var lastTL = Float.NaN
        private var lastTR = Float.NaN
        private var lastBL = Float.NaN
        private var lastBR = Float.NaN
        private var activeVisible = false

        val isReady: Boolean get() = drawable != null

        fun attach(view: View) {
            if (drawable != null || creationFailed || !view.isAttachedToWindow) return
            val created = BlurReflection.createFor(view)
            if (created != null) {
                drawable = created
                lastRadius = -1
                activeVisible = false
            } else {
                creationFailed = true
            }
        }

        /** 绘制四边同圆角局部模糊（供搜索胶囊、设置圆钮使用） */
        fun drawRoundRect(
            view: View,
            canvas: Canvas,
            rect: RectF,
            radiusPx: Int,
            cornerRadiusPx: Float
        ): Boolean = drawCorners(
            view, canvas, rect, radiusPx,
            cornerRadiusPx, cornerRadiusPx, cornerRadiusPx, cornerRadiusPx
        )

        /** 绘制仅顶部双圆角局部模糊（供贴底全宽半屏抽屉与搜索面板使用） */
        fun drawTopCorners(
            view: View,
            canvas: Canvas,
            rect: RectF,
            radiusPx: Int,
            topCornerRadiusPx: Float
        ): Boolean = drawCorners(
            view, canvas, rect, radiusPx,
            topCornerRadiusPx, topCornerRadiusPx, 0f, 0f
        )

        private fun drawCorners(
            view: View,
            canvas: Canvas,
            rect: RectF,
            radiusPx: Int,
            tl: Float,
            tr: Float,
            bl: Float,
            br: Float
        ): Boolean {
            if (suppressed || radiusPx <= 0 || rect.width() <= 1f || rect.height() <= 1f) {
                hideNow()
                return false
            }
            if (drawable == null && !creationFailed) {
                attach(view)
            }
            val d = drawable ?: return false
            if (!canvas.isHardwareAccelerated) return false

            val l = rect.left.roundToInt()
            val t = rect.top.roundToInt()
            val r = rect.right.roundToInt()
            val b = rect.bottom.roundToInt()
            if (r <= l || b <= t) {
                hideNow()
                return false
            }

            return try {
                if (l != lastL || t != lastT || r != lastR || b != lastB) {
                    d.setBounds(l, t, r, b)
                    lastL = l; lastT = t; lastR = r; lastB = b
                }
                if (tl != lastTL || tr != lastTR || bl != lastBL || br != lastBR) {
                    val m4 = BlurReflection.mSetCornerRadius4
                    val m1 = BlurReflection.mSetCornerRadius1
                    if (tl == tr && tr == bl && bl == br && m1 != null) {
                        m1.invoke(d, tl)
                    } else if (m4 != null) {
                        m4.invoke(d, tl, tr, bl, br)
                    } else if (m1 != null) {
                        m1.invoke(d, maxOf(tl, tr, bl, br))
                    }
                    lastTL = tl; lastTR = tr; lastBL = bl; lastBR = br
                }
                if (radiusPx != lastRadius) {
                    BlurReflection.mSetBlurRadius?.invoke(d, radiusPx)
                    lastRadius = radiusPx
                }
                if (!activeVisible) {
                    d.setVisible(true, false)
                    activeVisible = true
                }
                d.draw(canvas)
                true
            } catch (ex: Throwable) {
                Log.w(TAG, "localBlur draw failed: ${ex.javaClass.simpleName}: ${ex.message}")
                hideNow()
                false
            }
        }

        fun setSuppressed(suppress: Boolean) {
            if (suppressed == suppress) return
            suppressed = suppress
            if (suppress) hideNow()
        }

        fun hideNow() {
            val d = drawable ?: return
            if (lastRadius != 0) {
                runCatching { BlurReflection.mSetBlurRadius?.invoke(d, 0) }
                lastRadius = 0
            }
            if (activeVisible) {
                runCatching { d.setVisible(false, false) }
                activeVisible = false
            }
        }

        fun release() {
            hideNow()
            drawable = null
            creationFailed = false
            suppressed = false
            lastRadius = -1
            lastL = Int.MIN_VALUE
            lastT = Int.MIN_VALUE
            lastR = Int.MIN_VALUE
            lastB = Int.MIN_VALUE
            lastTL = Float.NaN
            lastTR = Float.NaN
            lastBL = Float.NaN
            lastBR = Float.NaN
            activeVisible = false
        }
    }

    /** 按矩形和颜色缓存 LinearGradient，确保 120Hz 滚动与打字期间每帧 0 对象分配。 */
    class ShaderCache {
        private var sheenTop = Float.NaN
        private var sheenBottom = Float.NaN
        private var sheenC1 = 0
        private var sheenC2 = 0
        private var sheenShader: LinearGradient? = null

        private var strokeTop = Float.NaN
        private var strokeBottom = Float.NaN
        private var strokeC1 = 0
        private var strokeC2 = 0
        private var strokeShader: LinearGradient? = null

        private var shadowTop = Float.NaN
        private var shadowBottom = Float.NaN
        private var shadowAlpha = -1
        private var shadowShader: LinearGradient? = null

        fun getSheen(top: Float, bottom: Float, c1: Int, c2: Int): LinearGradient {
            val existing = sheenShader
            if (existing != null && sheenTop == top && sheenBottom == bottom && sheenC1 == c1 && sheenC2 == c2) {
                return existing
            }
            val created = LinearGradient(0f, top, 0f, bottom, c1, c2, Shader.TileMode.CLAMP)
            sheenTop = top; sheenBottom = bottom; sheenC1 = c1; sheenC2 = c2
            sheenShader = created
            return created
        }

        fun getStroke(top: Float, bottom: Float, c1: Int, c2: Int): LinearGradient {
            val existing = strokeShader
            if (existing != null && strokeTop == top && strokeBottom == bottom && strokeC1 == c1 && strokeC2 == c2) {
                return existing
            }
            val created = LinearGradient(0f, top, 0f, bottom, c1, c2, Shader.TileMode.CLAMP)
            strokeTop = top; strokeBottom = bottom; strokeC1 = c1; strokeC2 = c2
            strokeShader = created
            return created
        }

        fun getTopShadow(top: Float, bottom: Float, peakAlpha: Int): LinearGradient {
            val existing = shadowShader
            if (existing != null && shadowTop == top && shadowBottom == bottom && shadowAlpha == peakAlpha) {
                return existing
            }
            val midAlpha = (peakAlpha * 0.34f).roundToInt().coerceIn(0, 255)
            val created = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(0x00000000, midAlpha shl 24, peakAlpha shl 24),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
            shadowTop = top; shadowBottom = bottom; shadowAlpha = peakAlpha
            shadowShader = created
            return created
        }
    }

    /** 检查系统当前是否允许跨窗口实时模糊（省电模式或开发者选项关闭时返回 false）。 */
    @JvmStatic
    fun isSystemBlurEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.isCrossWindowBlurEnabled == true
        } catch (_: Throwable) {
            false
        }
    }

    /** 强制清除一切全屏窗口模糊与全屏暗罩（绝不启用 FLAG_BLUR_BEHIND / FLAG_DIM_BEHIND）。 */
    @JvmStatic
    fun clearWindowBlur(lp: WindowManager.LayoutParams) {
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
        lp.dimAmount = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            lp.blurBehindRadius = 0
        }
    }

    /** 兼容旧签名：同样只做清除，绝不触发全屏模糊 */
    @JvmStatic
    fun applyWindowBlur(
        @Suppress("UNUSED_PARAMETER") context: Context,
        lp: WindowManager.LayoutParams,
        @Suppress("UNUSED_PARAMETER") palette: DockTheme.Palette,
        @Suppress("UNUSED_PARAMETER") suppress: Boolean = false
    ) {
        clearWindowBlur(lp)
    }

    /**
     * 在贴底抽屉上方透明留白区（0..sheetRect.top）绘制柔和外阴影，
     * 沿顶部双圆角自然包裹，避免白色背景上抽屉边界模糊消失。
     */
    @JvmStatic
    fun drawTopSheetShadow(
        canvas: Canvas,
        sheetRect: RectF,
        topRadiusPx: Float,
        shadowHeightPx: Float,
        peakAlpha: Int,
        fillPaint: Paint,
        clipPath: Path,
        shaderCache: ShaderCache
    ) {
        if (peakAlpha <= 0 || shadowHeightPx <= 1f || sheetRect.top <= 0.5f) return
        val shadowTop = (sheetRect.top - shadowHeightPx).coerceAtLeast(0f)
        val shadowBottom = sheetRect.top + topRadiusPx * 0.85f
        val r = topRadiusPx.coerceAtMost(sheetRect.width() / 2f)

        canvas.save()
        // 仅在抽屉外轮廓之上绘制阴影，绝不污染半透/清透抽屉内部
        clipPath.reset()
        val extendBottom = sheetRect.bottom + r
        clipPath.addRoundRect(sheetRect.left, sheetRect.top, sheetRect.right, extendBottom, r, r, Path.Direction.CW)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            canvas.clipOutPath(clipPath)
        }
        fillPaint.shader = shaderCache.getTopShadow(shadowTop, shadowBottom, peakAlpha)
        canvas.drawRect(sheetRect.left, shadowTop, sheetRect.right, shadowBottom, fillPaint)
        fillPaint.shader = null
        canvas.restore()
    }

    /**
     * 绘制贴底全宽半屏抽屉底板（仅顶部双圆角，左右底三边齐平贴边）：
     *  - 若 spec 为引擎 B 且有有效底图 → AGSL 光学折射液态玻璃；
     *  - 否则（引擎 A 或回退） → BackgroundBlurDrawable 局部实时模糊 → 底色 → 保护遮罩 → 顶部柔光。
     */
    @JvmStatic
    fun drawSheetSurface(
        view: View,
        canvas: Canvas,
        sheetRect: RectF,
        topRadiusPx: Float,
        spec: DockTheme.SurfaceSpec,
        blurRegion: LocalBlurRegion?,
        glassHolder: LiquidGlassEngine.SurfaceShaderHolder?,
        fillPaint: Paint,
        clipPath: Path,
        shaderCache: ShaderCache,
        density: Float,
        suppressed: Boolean
    ): Boolean {
        if (sheetRect.width() <= 1f || sheetRect.height() <= 1f) return false
        val r = topRadiusPx.coerceAtMost(minOf(sheetRect.width() / 2f, sheetRect.height()))
        val extendBottom = sheetRect.bottom + r

        // 1) 引擎 B：AGSL 液态玻璃折射
        var renderedByAgsl = false
        if (!suppressed && spec.isEngineB && glassHolder != null) {
            renderedByAgsl = glassHolder.draw(
                view = view,
                canvas = canvas,
                rect = sheetRect,
                tl = r, tr = r, br = 0f, bl = 0f,
                spec = spec,
                density = density
            )
            if (renderedByAgsl) {
                blurRegion?.hideNow()
            }
        }

        if (!renderedByAgsl) {
            // 2) 引擎 A（或引擎 B 截图未就绪时的自动优雅回退）
            if (!suppressed && blurRegion != null && spec.wantsBlur) {
                blurRegion.drawTopCorners(view, canvas, sheetRect, spec.blurRadiusPx, r)
            } else {
                blurRegion?.hideNow()
            }

            clipPath.reset()
            clipPath.addRoundRect(sheetRect.left, sheetRect.top, sheetRect.right, extendBottom, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            // 固态模式 100% 不透明填充，跳过保护遮罩保证零透底
            fillPaint.shader = null
            fillPaint.color = spec.fillColor
            canvas.drawRect(sheetRect, fillPaint)

            if (spec.style != DockTheme.STYLE_SOLID && spec.scrimColor != 0) {
                fillPaint.color = spec.scrimColor
                canvas.drawRect(sheetRect, fillPaint)
            }
            canvas.restore()
        }

        // 3) 顶部柔光高光带（固态下极为克制，玻璃/抽屉更立体）
        if (spec.highlightColor != 0 && spec.highlightRatio > 0.01f) {
            val sheenBottom = (sheetRect.top + sheetRect.height() * spec.highlightRatio).coerceAtMost(sheetRect.bottom)
            clipPath.reset()
            clipPath.addRoundRect(sheetRect.left, sheetRect.top, sheetRect.right, extendBottom, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            fillPaint.shader = shaderCache.getSheen(
                sheetRect.top, sheenBottom, spec.highlightColor, spec.highlightBottomColor
            )
            canvas.drawRect(sheetRect.left, sheetRect.top, sheetRect.right, sheenBottom, fillPaint)
            fillPaint.shader = null
            canvas.restore()
        }

        return renderedByAgsl
    }

    /**
     * 在贴底抽屉顶部绘制双层清晰细线边界（仅顶边与顶部双圆角弧，左右底贴边不画）：
     *  - 外层深色极细描边（防白色背景下抽屉上沿消失）
     *  - 内层精致高光亮边（模拟玻璃/抽屉顶光厚度）
     */
    @JvmStatic
    fun drawTopSheetDoubleBorder(
        canvas: Canvas,
        sheetRect: RectF,
        topRadiusPx: Float,
        spec: DockTheme.SurfaceSpec,
        strokePaint: Paint,
        borderPath: Path,
        density: Float
    ) {
        val r = topRadiusPx.coerceAtMost(minOf(sheetRect.width() / 2f, sheetRect.height()))
        val left = sheetRect.left
        val top = sheetRect.top
        val right = sheetRect.right
        val bottomY = top + r

        strokePaint.shader = null
        strokePaint.strokeCap = Paint.Cap.ROUND

        // 1) 外层极细深色描边
        if (spec.outerHairlineWidthDp > 0f && spec.outerHairlineColor != 0) {
            val ow = spec.outerHairlineWidthDp * density
            val inset = ow * 0.5f
            val or = (r - inset).coerceAtLeast(0f)
            buildTopArcPath(borderPath, left + inset, top + inset, right - inset, bottomY, or)
            strokePaint.strokeWidth = ow
            strokePaint.color = spec.outerHairlineColor
            canvas.drawPath(borderPath, strokePaint)
        }

        // 2) 内层精致高光亮边：由实到虚平滑纵向渐隐（顶边中心最清晰，沿双圆角弧向下自然淡出至全透明）
        if (spec.strokeWidthDp > 0f && spec.strokeTopColor != 0) {
            val ow = (spec.outerHairlineWidthDp * density).coerceAtLeast(0f)
            val iw = spec.strokeWidthDp * density
            val inset = ow + iw * 0.5f
            val ir = (r - inset).coerceAtLeast(0f)
            val fadeEndY = (top + r * 1.15f).coerceAtLeast(bottomY + iw)
            buildTopArcPath(borderPath, left + inset, top + inset, right - inset, bottomY + iw * 0.5f, ir)

            val rgb = spec.strokeTopColor and 0x00FFFFFF
            val peakA = Color.alpha(spec.strokeTopColor).coerceIn(0, 255)
            val c0 = (peakA shl 24) or rgb
            val c1 = (((peakA * 0.52f).roundToInt().coerceIn(0, 255)) shl 24) or rgb
            val c2 = (((peakA * 0.14f).roundToInt().coerceIn(0, 255)) shl 24) or rgb
            val c3 = rgb // alpha = 0

            strokePaint.strokeWidth = iw
            strokePaint.color = Color.WHITE
            strokePaint.shader = LinearGradient(
                0f, top + inset, 0f, fadeEndY,
                intArrayOf(c0, c1, c2, c3),
                floatArrayOf(0f, 0.38f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(borderPath, strokePaint)
            strokePaint.shader = null
        }
    }

    private fun buildTopArcPath(
        path: Path,
        left: Float,
        top: Float,
        right: Float,
        arcEndY: Float,
        radius: Float
    ) {
        path.reset()
        if (radius <= 0.5f) {
            path.moveTo(left, top)
            path.lineTo(right, top)
            return
        }
        path.moveTo(left, arcEndY)
        path.arcTo(left, top, left + radius * 2f, top + radius * 2f, 180f, 90f, false)
        path.lineTo(right - radius, top)
        path.arcTo(right - radius * 2f, top, right, top + radius * 2f, 270f, 90f, false)
    }

    /** 绘制单个四边圆角表面（支持引擎 B 液态玻璃折射 + 引擎 A 实时模糊 + 双层清晰描边）。 */
    @JvmStatic
    fun drawSurfaceRoundRect(
        view: View,
        canvas: Canvas,
        rect: RectF,
        cornerRadiusPx: Float,
        spec: DockTheme.SurfaceSpec,
        blurRegion: LocalBlurRegion?,
        fillPaint: Paint,
        strokePaint: Paint,
        clipPath: Path,
        density: Float,
        shaderCache: ShaderCache,
        drawStroke: Boolean = true,
        glassHolder: LiquidGlassEngine.SurfaceShaderHolder? = null,
        blurSuppressed: Boolean = false
    ) {
        if (rect.width() <= 1f || rect.height() <= 1f) return
        val r = cornerRadiusPx.coerceAtMost(minOf(rect.width(), rect.height()) / 2f)

        var renderedByAgsl = false
        if (!blurSuppressed && spec.isEngineB && glassHolder != null) {
            renderedByAgsl = glassHolder.draw(
                view = view,
                canvas = canvas,
                rect = rect,
                tl = r, tr = r, br = r, bl = r,
                spec = spec,
                density = density
            )
            if (renderedByAgsl) {
                blurRegion?.hideNow()
            }
        }

        if (!renderedByAgsl) {
            if (blurRegion != null) {
                if (!blurSuppressed && spec.wantsBlur) {
                    blurRegion.drawRoundRect(view, canvas, rect, spec.blurRadiusPx, r)
                } else {
                    blurRegion.hideNow()
                }
            }

            fillPaint.shader = null
            fillPaint.color = spec.fillColor
            canvas.drawRoundRect(rect, r, r, fillPaint)

            if (spec.style != DockTheme.STYLE_SOLID && spec.scrimColor != 0) {
                fillPaint.color = spec.scrimColor
                canvas.drawRoundRect(rect, r, r, fillPaint)
            }
        }

        // 顶部柔光 / 镜面高光带
        if (spec.highlightColor != 0 && spec.highlightRatio > 0.01f) {
            val sheenBottom = rect.top + rect.height() * spec.highlightRatio
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
            canvas.clipPath(clipPath)
            fillPaint.shader = shaderCache.getSheen(
                rect.top, sheenBottom, spec.highlightColor, spec.highlightBottomColor
            )
            canvas.drawRect(rect.left, rect.top, rect.right, sheenBottom, fillPaint)
            fillPaint.shader = null
            canvas.restore()
        }

        if (drawStroke) {
            drawDoubleSurfaceBorder(canvas, rect, r, spec, strokePaint, density, shaderCache)
        }
    }

    /** 双层圆角清晰描边（外层深色极细防白底消失 + 内层上亮下柔镜面高光）。 */
    @JvmStatic
    fun drawDoubleSurfaceBorder(
        canvas: Canvas,
        rect: RectF,
        cornerRadiusPx: Float,
        spec: DockTheme.SurfaceSpec,
        strokePaint: Paint,
        density: Float,
        shaderCache: ShaderCache
    ) {
        val ow = if (spec.outerHairlineColor != 0) spec.outerHairlineWidthDp * density else 0f
        if (ow > 0f) {
            strokePaint.shader = null
            strokePaint.color = spec.outerHairlineColor
            strokePaint.strokeWidth = ow
            val inset = ow * 0.5f
            val sr = (cornerRadiusPx - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(
                rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset,
                sr, sr, strokePaint
            )
        }

        if (spec.strokeWidthDp > 0f && spec.strokeTopColor != 0) {
            val sw = spec.strokeWidthDp * density
            strokePaint.strokeWidth = sw
            if (spec.strokeTopColor != spec.strokeBottomColor) {
                strokePaint.shader = shaderCache.getStroke(
                    rect.top, rect.bottom, spec.strokeTopColor, spec.strokeBottomColor
                )
            } else {
                strokePaint.shader = null
                strokePaint.color = spec.strokeTopColor
            }
            val inset = ow + sw * 0.5f
            val sr = (cornerRadiusPx - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(
                rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset,
                sr, sr, strokePaint
            )
            strokePaint.shader = null
        }
    }

    /** 兼容旧签名：保留供外部直接调用 */
    @JvmStatic
    fun drawSurfaceBorder(
        canvas: Canvas,
        rect: RectF,
        cornerRadiusPx: Float,
        spec: DockTheme.SurfaceSpec,
        strokePaint: Paint,
        density: Float,
        shaderCache: ShaderCache
    ) {
        drawDoubleSurfaceBorder(canvas, rect, cornerRadiusPx, spec, strokePaint, density, shaderCache)
    }
}
