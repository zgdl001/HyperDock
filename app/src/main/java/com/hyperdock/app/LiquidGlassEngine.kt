package com.hyperdock.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import java.lang.reflect.Modifier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 引擎 B：基于 Android 13+ (API 33+) AGSL RuntimeShader 的真实光学折射液态玻璃引擎。
 *
 * 特点：
 *  - 仅在主窗 / 底部按钮 / 搜索面板选用「标准玻璃」或「清透玻璃」时才按需触发；
 *  - 使用 AccessibilityService.takeScreenshot(DEFAULT_DISPLAY) 零拷贝 HardwareBuffer 获取瞬时底图，
 *    包成 HARDWARE Bitmap 后立刻 close() HardwareBuffer，并在 hideDock() / onDestroy() 时安全回收，零内存泄漏；
 *  - 通过反射安全解析 DockAccessibilityService 实例（不强依赖额外方法签名），若尚未开启
 *    android:canTakeScreenshot="true"、API 不支持或截屏失败，立即优雅回退到引擎 A（BackgroundBlurDrawable）；
 *  - 120Hz 绘制路径零对象分配（复用 RuntimeShader / BitmapShader / Paint）。
 */
object LiquidGlassEngine {

    private const val TAG = "HyperDock"
    private const val MIN_CAPTURE_INTERVAL_MS = 380L
    private const val MAX_STALE_MS = 45_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureExec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hyperdock-glass-cap").apply { isDaemon = true }
    }
    private val captureInFlight = AtomicBoolean(false)
    private val lastCaptureAtMs = AtomicLong(0L)
    private val warnedNoScreenshotCap = AtomicBoolean(false)

    @Volatile private var cachedBitmap: Bitmap? = null
    @Volatile private var cachedShader: BitmapShader? = null
    @Volatile private var cachedScreenW: Int = 0
    @Volatile private var cachedScreenH: Int = 0
    @Volatile private var captureAvailable: Boolean = true

    private val lock = Any()
    private val tmpLoc = IntArray(2)

    /**
     * AGSL 光学折射液态玻璃着色器（严格遵循 Android 13+ AGSL 规范）：
     *  - SDF 精确四独立圆角矩形（uRadii = tl, tr, br, bl）
     *  - 边缘光学透镜畸变折射（中心平直、越靠近边缘折射越强）
     *  - 标准玻璃：5 采样局部柔雾平均 + 厚玻璃高光亮边
     *  - 清透玻璃：高透背景 + R/G/B 色散棱镜折射 + 防文字干扰护字遮罩 + 精致水滴边缘高光
     */
    private const val LIQUID_GLASS_AGSL = """
        uniform shader uBackdrop;
        uniform float2 uScreenSize;
        uniform float2 uViewOrigin;
        uniform float4 uRect;
        uniform float4 uRadii;
        uniform float uEdgeWidth;
        uniform float uRefraction;
        uniform float uDispersion;
        uniform float uFrostMix;
        uniform float uRimStrength;
        uniform float uPrismStrength;
        uniform float4 uTintColor;
        uniform float4 uScrimColor;

        float sdRoundedBox(float2 p, float2 halfSize, float4 radii) {
            float r = (p.x > 0.0)
                ? ((p.y > 0.0) ? radii.z : radii.y)
                : ((p.y > 0.0) ? radii.w : radii.x);
            float2 q = abs(p) - halfSize + r;
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        half3 sampleClamped(float2 screenPt) {
            float2 safe = clamp(screenPt, float2(0.0, 0.0), max(uScreenSize - float2(1.0, 1.0), float2(1.0, 1.0)));
            return uBackdrop.eval(safe).rgb;
        }

        half4 main(float2 fragCoord) {
            float2 center = 0.5 * (uRect.xy + uRect.zw);
            float2 halfSize = 0.5 * (uRect.zw - uRect.xy);
            float2 p = fragCoord - center;
            float sdf = sdRoundedBox(p, halfSize, uRadii);
            if (sdf > 0.5) {
                return half4(0.0);
            }

            float insideDist = max(-sdf, 0.0);
            float ew = max(uEdgeWidth, 1.0);
            float edgeT = clamp(1.0 - insideDist / ew, 0.0, 1.0);
            // 平滑透镜曲率：边缘处折射明显，内部迅速归零保证图标文字锐利
            float lens = edgeT * edgeT * (2.1 - 1.1 * edgeT);

            // 中心差分法求外法线（避免极端圆角处除零）
            float eps = 1.5;
            float gx = sdRoundedBox(p + float2(eps, 0.0), halfSize, uRadii)
                     - sdRoundedBox(p - float2(eps, 0.0), halfSize, uRadii);
            float gy = sdRoundedBox(p + float2(0.0, eps), halfSize, uRadii)
                     - sdRoundedBox(p - float2(0.0, eps), halfSize, uRadii);
            float gLen = max(length(float2(gx, gy)), 0.0001);
            float2 normal = float2(gx, gy) / gLen;

            float2 baseScreen = uViewOrigin + fragCoord;
            float2 refractShift = -normal * (lens * uRefraction);
            float2 sampleBase = baseScreen + refractShift;

            // R/G/B 微色散（水滴/棱镜光学边缘）
            float disp = lens * uDispersion;
            half3 crisp;
            if (disp > 0.08) {
                float2 dVec = normal * disp;
                half rC = sampleClamped(sampleBase + dVec).r;
                half gC = sampleClamped(sampleBase).g;
                half bC = sampleClamped(sampleBase - dVec).b;
                crisp = half3(rC, gC, bC);
            } else {
                crisp = sampleClamped(sampleBase);
            }

            // 标准玻璃轻度局部雾化（5 采样十字核，兼顾 120Hz 性能）
            half3 refracted = crisp;
            if (uFrostMix > 0.01) {
                float spread = 6.0 + 10.0 * uFrostMix;
                half3 avg = crisp * 0.36;
                avg += sampleClamped(sampleBase + float2(spread, 0.0)) * 0.16;
                avg += sampleClamped(sampleBase - float2(spread, 0.0)) * 0.16;
                avg += sampleClamped(sampleBase + float2(0.0, spread)) * 0.16;
                avg += sampleClamped(sampleBase - float2(0.0, spread)) * 0.16;
                refracted = mix(crisp, avg, half(uFrostMix));
            }

            // 保护遮罩（避免高透清透玻璃下背景文字穿透干扰前景图标）
            half3 color = mix(refracted, half3(uScrimColor.rgb), half(uScrimColor.a));
            // 材质基础色调叠加
            color = mix(color, half3(uTintColor.rgb), half(uTintColor.a));

            // 镜面高光与棱镜边缘反光（模拟厚玻璃/水滴顶光与斜角菲涅尔反射）
            float fresnel = pow(edgeT, 3.2);
            float topLight = clamp(0.65 - normal.y * 0.72, 0.0, 1.0);
            float rimGlow = fresnel * topLight * uRimStrength;

            // 细腻彩虹棱镜边缘带
            float prismBand = exp(-pow((insideDist - 2.6) / 3.4, 2.0)) * uPrismStrength * (0.45 + 0.55 * topLight);
            half3 prismTint = half3(0.76, 0.89, 1.0) * half(0.65 + 0.35 * sin(normal.x * 3.14159));
            color += half3(rimGlow) + prismTint * half(prismBand * 0.42);

            float aa = clamp(0.5 - sdf, 0.0, 1.0);
            return half4(clamp(color, half3(0.0), half3(1.0)) * half(aa), half(aa));
        }
    """

    /**
     * V2.0 面板内实时 GPU RenderNode 液态玻璃着色器（API 33+）：
     *  - 输入 uContent 已经过 RenderEffect 链式预处理：blur(24) → saturation(1.79)
     *  - 本着色器负责：边缘凸透镜折射(4px 级别)、tint 叠加(9%)、内发光(4%)、精确胶囊/圆形 SDF 裁剪。
     *  - 外投影(28%)与锐利细高光边(60%, max(0.25dp, 1px))由 Canvas 层绘制保证绝对锐利。
     */
    private const val IN_PANEL_GLASS_AGSL = """
        uniform shader uContent;
        uniform float2 uSize;
        uniform float uRadius;
        uniform float uEdgeWidth;
        uniform float uRefraction;
        uniform float uDispersion;
        uniform float uInnerGlow;
        uniform float4 uTintColor;

        float sdCapsuleOrCircle(float2 p, float2 halfSize, float r) {
            float cr = min(r, min(halfSize.x, halfSize.y));
            float2 q = abs(p) - halfSize + cr;
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - cr;
        }

        half3 sampleSafe(float2 pt) {
            float2 safe = clamp(pt, float2(0.0, 0.0), max(uSize - float2(1.0, 1.0), float2(1.0, 1.0)));
            return uContent.eval(safe).rgb;
        }

        half4 main(float2 fragCoord) {
            float2 halfSize = 0.5 * uSize;
            float2 p = fragCoord - halfSize;
            float sdf = sdCapsuleOrCircle(p, halfSize, uRadius);
            if (sdf > 0.5) {
                return half4(0.0);
            }

            float insideDist = max(-sdf, 0.0);
            float ew = max(uEdgeWidth, 1.0);
            float edgeT = clamp(1.0 - insideDist / ew, 0.0, 1.0);
            float lens = edgeT * edgeT * (2.0 - edgeT);

            float eps = 1.4;
            float gx = sdCapsuleOrCircle(p + float2(eps, 0.0), halfSize, uRadius)
                     - sdCapsuleOrCircle(p - float2(eps, 0.0), halfSize, uRadius);
            float gy = sdCapsuleOrCircle(p + float2(0.0, eps), halfSize, uRadius)
                     - sdCapsuleOrCircle(p - float2(0.0, eps), halfSize, uRadius);
            float gLen = max(length(float2(gx, gy)), 0.0001);
            float2 normal = float2(gx, gy) / gLen;

            float2 samplePt = fragCoord - normal * (lens * uRefraction);
            float disp = lens * uDispersion;
            half3 color;
            if (disp > 0.08) {
                float2 dVec = normal * disp;
                half rC = sampleSafe(samplePt + dVec).r;
                half gC = sampleSafe(samplePt).g;
                half bC = sampleSafe(samplePt - dVec).b;
                color = half3(rC, gC, bC);
            } else {
                color = sampleSafe(samplePt);
            }

            // 9% 主题自适应 tint 叠加
            color = mix(color, half3(uTintColor.rgb), half(uTintColor.a));

            // 4% 柔和内发光（顶部与内缘微亮）
            float topLight = clamp(0.65 - normal.y * 0.55, 0.0, 1.0);
            float glow = (pow(edgeT, 2.4) * (0.55 + 0.45 * topLight) + 0.18 * (1.0 - fragCoord.y / max(uSize.y, 1.0))) * uInnerGlow;
            color += half3(glow);

            float aa = clamp(0.5 - sdf, 0.0, 1.0);
            return half4(clamp(color, half3(0.0), half3(1.0)) * half(aa), half(aa));
        }
    """

    /**
     * V2.0 面板内实时液态玻璃透镜（绑定悬浮搜索大胶囊 / 设置正圆）。
     * RenderEffect 链严格按序执行：blur → saturation(1.79) → AGSL(refraction + tint + innerGlow + SDF)。
     */
    class InPanelLensNode(private val nodeName: String = "hyperdock-lens") {
        private var lensNode: Any? = null
        private var shader: Any? = null
        private var satMatrix: ColorMatrix? = null
        private var lastBlurSigma = Float.NaN
        private var lastSaturation = Float.NaN
        private var baseEffect: Any? = null
        private var effectFailed = false

        fun draw(
            canvas: Canvas,
            sourceGridNode: Any?,
            rect: RectF,
            cornerRadiusPx: Float,
            backdropTintColor: Int,
            spec: DockTheme.SurfaceSpec,
            density: Float
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
            if (effectFailed || !canvas.isHardwareAccelerated || spec.style == DockTheme.STYLE_SOLID) return false
            val gridNode = sourceGridNode as? RenderNode ?: return false
            val w = rect.width().toInt()
            val h = rect.height().toInt()
            if (w <= 2 || h <= 2) return false

            return try {
                val node = (lensNode as? RenderNode) ?: RenderNode(nodeName).also {
                    lensNode = it
                }
                val rs = (shader as? RuntimeShader) ?: RuntimeShader(IN_PANEL_GLASS_AGSL).also {
                    shader = it
                }

                // 1) blurRadius 24 (tuner) → 560dpi 下约 46px 高斯核，彻底柔化后方锐利文字并保留图标色彩
                val rawBlur = if (spec.lensBlurRadiusPx > 0f) spec.lensBlurRadiusPx else 24f
                val blurSigma = (rawBlur * density * 0.55f).coerceIn(8f, 84f)
                val sat = if (spec.lensSaturation > 0f) spec.lensSaturation else 1.79f

                // 复用 blur + saturation RenderEffect 链（仅参数变化时重建）
                val preEffect = if (baseEffect is RenderEffect && lastBlurSigma == blurSigma && lastSaturation == sat) {
                    baseEffect as RenderEffect
                } else {
                    val blurEff = RenderEffect.createBlurEffect(blurSigma, blurSigma, Shader.TileMode.CLAMP)
                    val cm = satMatrix ?: ColorMatrix().also { satMatrix = it }
                    cm.setSaturation(sat)
                    val satEff = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
                    val chained = RenderEffect.createChainEffect(satEff, blurEff)
                    lastBlurSigma = blurSigma
                    lastSaturation = sat
                    baseEffect = chained
                    chained
                }

                // 2) AGSL 参数：refraction 4px (按 density 适度映射)、innerGlow 4%、tint 9%
                val refractPx = (spec.glassRefractionDp * density * 0.50f).coerceAtLeast(0f)
                val edgeW = (spec.glassEdgeWidthDp * density).coerceAtLeast(10f)
                rs.setFloatUniform("uSize", w.toFloat(), h.toFloat())
                rs.setFloatUniform("uRadius", cornerRadiusPx)
                rs.setFloatUniform("uEdgeWidth", edgeW)
                val dispPx = (spec.glassDispersionDp * density * 0.45f).coerceAtLeast(0f)
                rs.setFloatUniform("uRefraction", refractPx)
                rs.setFloatUniform("uDispersion", dispPx)
                rs.setFloatUniform("uInnerGlow", spec.lensInnerGlow)
                rs.setFloatUniform(
                    "uTintColor",
                    Color.red(spec.fillColor) / 255f,
                    Color.green(spec.fillColor) / 255f,
                    Color.blue(spec.fillColor) / 255f,
                    Color.alpha(spec.fillColor) / 255f
                )

                val shaderEff = RenderEffect.createRuntimeShaderEffect(rs, "uContent")
                val finalEff = RenderEffect.createChainEffect(shaderEff, preEffect)

                // 适当扩边录制避免模糊边缘发黑/裁剪
                val pad = (blurSigma * 1.15f).toInt().coerceIn(8, 72)
                node.setPosition(0, 0, w, h)
                val rec = node.beginRecording(w, h)
                // 强制使用不透明底色预填充 RenderNode，杜绝 0x00000000 透明黑在模糊后渗成黑边/黑块
                val safeBackdrop = if (Color.alpha(backdropTintColor) == 255) {
                    backdropTintColor
                } else {
                    if (spec.needsTextShadow) 0xFF1A1E28.toInt() else 0xFFF5F7FA.toInt()
                }
                rec.drawColor(safeBackdrop)
                rec.save()
                rec.clipRect(-pad, -pad, w + pad, h + pad)
                rec.translate(-rect.left, -rect.top)
                rec.drawRenderNode(gridNode)
                rec.restore()
                node.endRecording()

                node.setRenderEffect(finalEff)

                val save = canvas.save()
                canvas.translate(rect.left, rect.top)
                canvas.drawRenderNode(node)
                canvas.restoreToCount(save)
                true
            } catch (t: Throwable) {
                effectFailed = true
                Log.w(TAG, "inPanelLens[$nodeName] failed, fallback: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
        }

        fun release() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val n = lensNode as? RenderNode
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        n?.setRenderEffect(null)
                    }
                    n?.discardDisplayList()
                }
            }
            lensNode = null
            shader = null
            baseEffect = null
            lastBlurSigma = Float.NaN
            lastSaturation = Float.NaN
            effectFailed = false
        }
    }

    /** 每个 View 持有的轻量着色器绘制器（零每帧对象分配） */
    class SurfaceShaderHolder {
        private var shader: Any? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var boundBackdrop: BitmapShader? = null

        fun draw(
            view: View,
            canvas: Canvas,
            rect: RectF,
            tl: Float,
            tr: Float,
            br: Float,
            bl: Float,
            spec: DockTheme.SurfaceSpec,
            density: Float
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
            if (!canvas.isHardwareAccelerated || !spec.isEngineB) return false
            val bs = activeShader() ?: return false
            val sw = cachedScreenW
            val sh = cachedScreenH
            if (sw <= 0 || sh <= 0) return false

            return try {
                val rs = (shader as? RuntimeShader) ?: RuntimeShader(LIQUID_GLASS_AGSL).also {
                    shader = it
                }
                if (boundBackdrop !== bs) {
                    rs.setInputShader("uBackdrop", bs)
                    boundBackdrop = bs
                }
                view.getLocationOnScreen(tmpLoc)
                rs.setFloatUniform("uScreenSize", sw.toFloat(), sh.toFloat())
                rs.setFloatUniform("uViewOrigin", tmpLoc[0].toFloat(), tmpLoc[1].toFloat())
                rs.setFloatUniform("uRect", rect.left, rect.top, rect.right, rect.bottom)
                rs.setFloatUniform("uRadii", tl, tr, br, bl)
                rs.setFloatUniform("uEdgeWidth", spec.glassEdgeWidthDp * density)
                rs.setFloatUniform("uRefraction", spec.glassRefractionDp * density)
                rs.setFloatUniform("uDispersion", spec.glassDispersionDp * density)
                rs.setFloatUniform("uFrostMix", spec.glassFrostMix)
                rs.setFloatUniform("uRimStrength", spec.glassRimStrength)
                rs.setFloatUniform("uPrismStrength", spec.glassPrismStrength)
                rs.setFloatUniform(
                    "uTintColor",
                    Color.red(spec.fillColor) / 255f,
                    Color.green(spec.fillColor) / 255f,
                    Color.blue(spec.fillColor) / 255f,
                    Color.alpha(spec.fillColor) / 255f
                )
                rs.setFloatUniform(
                    "uScrimColor",
                    Color.red(spec.scrimColor) / 255f,
                    Color.green(spec.scrimColor) / 255f,
                    Color.blue(spec.scrimColor) / 255f,
                    Color.alpha(spec.scrimColor) / 255f
                )
                paint.shader = rs
                canvas.drawRect(rect, paint)
                paint.shader = null
                true
            } catch (t: Throwable) {
                Log.w(TAG, "liquidGlass draw failed, fallback engine A: ${t.javaClass.simpleName}: ${t.message}")
                paint.shader = null
                false
            }
        }

        fun release() {
            paint.shader = null
            boundBackdrop = null
            shader = null
        }
    }

    @JvmStatic
    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && captureAvailable

    @JvmStatic
    fun hasValidBackdrop(): Boolean = activeShader() != null

    private fun activeShader(): BitmapShader? {
        synchronized(lock) {
            val bmp = cachedBitmap
            val bs = cachedShader
            if (bmp == null || bs == null || bmp.isRecycled) return null
            if (System.currentTimeMillis() - lastCaptureAtMs.get() > MAX_STALE_MS) return null
            return bs
        }
    }

    /**
     * 在挂载悬浮面板**之前**按需调用：仅当引擎 B 被选中时截取当前屏幕底图。
     * 回调必然在主线程执行，且不会无限阻塞呼出动画（失败/超时立即走引擎 A 回退）。
     */
    @JvmStatic
    fun captureBackdropBeforeSummon(
        wm: WindowManager?,
        onComplete: (ok: Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            mainHandler.post { onComplete(false) }
            return
        }
        val svc = resolveAccessibilityService(wm)
        if (svc == null) {
            if (warnedNoScreenshotCap.compareAndSet(false, true)) {
                Log.w(TAG, "liquidGlass: AccessibilityService instance unavailable, fallback engine A")
            }
            mainHandler.post { onComplete(false) }
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastCaptureAtMs.get() < MIN_CAPTURE_INTERVAL_MS && activeShader() != null) {
            mainHandler.post { onComplete(true) }
            return
        }
        if (!captureInFlight.compareAndSet(false, true)) {
            mainHandler.post { onComplete(activeShader() != null) }
            return
        }

        // 双保险超时：防止 ROM 在异常状态下未回调导致面板延迟呼出
        val finished = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (finished.compareAndSet(false, true)) {
                captureInFlight.set(false)
                Log.w(TAG, "liquidGlass: takeScreenshot timeout, fallback engine A")
                onComplete(activeShader() != null)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 240L)

        try {
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExec,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hwBmp: Bitmap? = null
                        val hwBuf = screenshot.hardwareBuffer
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                            if (wrapped != null) {
                                hwBmp = wrapped
                                replaceCachedBackdrop(wrapped)
                                captureAvailable = true
                                lastCaptureAtMs.set(System.currentTimeMillis())
                                if (finished.compareAndSet(false, true)) {
                                    captureInFlight.set(false)
                                    mainHandler.removeCallbacks(timeoutRunnable)
                                    mainHandler.post { onComplete(true) }
                                }
                            } else {
                                if (finished.compareAndSet(false, true)) {
                                    captureInFlight.set(false)
                                    mainHandler.removeCallbacks(timeoutRunnable)
                                    mainHandler.post { onComplete(false) }
                                }
                            }
                        } catch (t: Throwable) {
                            hwBmp?.let { safeRecycle(it) }
                            Log.w(TAG, "liquidGlass wrapHardwareBuffer failed: ${t.javaClass.simpleName}")
                            if (finished.compareAndSet(false, true)) {
                                captureInFlight.set(false)
                                mainHandler.removeCallbacks(timeoutRunnable)
                                mainHandler.post { onComplete(false) }
                            }
                        } finally {
                            // wrapHardwareBuffer 已持有底层缓冲引用，此处必须立即 close 防止 fd 泄漏
                            runCatching { hwBuf.close() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) {
                            if (warnedNoScreenshotCap.compareAndSet(false, true)) {
                                Log.w(
                                    TAG,
                                    "liquidGlass: takeScreenshot errorCode=$errorCode (请确认 accessibility_service_config.xml 已添加 canTakeScreenshot=\"true\" 并重开关无障碍)"
                                )
                            }
                        } else {
                            Log.w(TAG, "liquidGlass: takeScreenshot failed errorCode=$errorCode")
                        }
                        if (finished.compareAndSet(false, true)) {
                            captureInFlight.set(false)
                            mainHandler.removeCallbacks(timeoutRunnable)
                            val reuse = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                                activeShader() != null
                            mainHandler.post { onComplete(reuse) }
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "liquidGlass: takeScreenshot threw ${t.javaClass.simpleName}: ${t.message}")
            if (finished.compareAndSet(false, true)) {
                captureInFlight.set(false)
                mainHandler.removeCallbacks(timeoutRunnable)
                mainHandler.post { onComplete(false) }
            }
        }
    }

    private fun replaceCachedBackdrop(next: Bitmap) {
        val nextShader = BitmapShader(next, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val old: Bitmap?
        synchronized(lock) {
            old = cachedBitmap
            cachedBitmap = next
            cachedShader = nextShader
            cachedScreenW = next.width
            cachedScreenH = next.height
        }
        if (old != null && old !== next) {
            // 延迟一帧回收旧 Bitmap，确保正在提交的 RenderThread 帧安全完成
            mainHandler.postDelayed({ safeRecycle(old) }, 64L)
        }
    }

    /** 收起或销毁时立即释放截图缓存与显存，保持空闲 0 额外内存 */
    @JvmStatic
    fun releaseBackdrop() {
        val old: Bitmap?
        synchronized(lock) {
            old = cachedBitmap
            cachedBitmap = null
            cachedShader = null
            cachedScreenW = 0
            cachedScreenH = 0
        }
        if (old != null) {
            mainHandler.postDelayed({ safeRecycle(old) }, 64L)
        }
    }

    private fun safeRecycle(bmp: Bitmap) {
        try {
            if (!bmp.isRecycled) bmp.recycle()
        } catch (_: Throwable) {
        }
    }

    /**
     * 安全解析 DockAccessibilityService 实例：
     *  1) 检查 DockAccessibilityService 常见静态方法/字段（current / instance / getInstance / sInstance）；
     *  2) 从 WindowManagerImpl.mContext 反解（若 activeWm 为无障碍 WindowManager）。
     */

    /**
     * V2.5 零卡顿底图亮度采样（仅在 MODE_SYSTEM 呼出瞬间调用一次）：
     *  - 复用 AccessibilityService.takeScreenshot(DEFAULT_DISPLAY)，超时 140ms 立即回退，绝不阻塞呼出。
     *  - 仅采样屏幕下半区 y ∈ [50%..95%] 的 16×8 稀疏网格（128 像素），计算 Rec.709 相对亮度：
     *      L = (0.2126*r + 0.7152*g + 0.0722*b) / 255f
     *  - 采样完成后立刻关闭 HardwareBuffer 并回收临时 Bitmap，零内存泄漏。
     */
    fun sampleBottomLuminance(
        wm: WindowManager?,
        timeoutMs: Long = 140L,
        onResult: (avgLuminance: Float?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        val svc = resolveAccessibilityService(wm)
        if (svc == null) {
            onResult(null)
            return
        }

        val done = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (done.compareAndSet(false, true)) {
                Log.d(TAG, "backdropLum timeout (${timeoutMs}ms), fallback to previous/system theme")
                onResult(null)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, timeoutMs)

        try {
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                svc.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hb: android.hardware.HardwareBuffer? = null
                        var hwBmp: Bitmap? = null
                        var swBmp: Bitmap? = null
                        var avgLum: Float? = null
                        try {
                            if (!done.compareAndSet(false, true)) return
                            mainHandler.removeCallbacks(timeoutRunnable)
                            hb = screenshot.hardwareBuffer
                            val cs = screenshot.colorSpace
                                ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                            hwBmp = Bitmap.wrapHardwareBuffer(hb, cs)
                            if (hwBmp != null) {
                                swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                if (swBmp != null) {
                                    val w = swBmp.width
                                    val h = swBmp.height
                                    if (w >= 16 && h >= 16) {
                                        val cols = 16
                                        val rows = 8
                                        val yStart = (h * 0.50f).toInt()
                                        val yEnd = (h * 0.95f).toInt().coerceAtLeast(yStart + 1)
                                        var sum = 0.0
                                        var count = 0
                                        for (ri in 0 until rows) {
                                            val y = (yStart + ((yEnd - yStart) * (ri + 0.5f) / rows)).toInt()
                                                .coerceIn(0, h - 1)
                                            for (ci in 0 until cols) {
                                                val x = (w * (ci + 0.5f) / cols).toInt()
                                                    .coerceIn(0, w - 1)
                                                val px = swBmp.getPixel(x, y)
                                                val r = (px shr 16) and 0xFF
                                                val g = (px shr 8) and 0xFF
                                                val b = px and 0xFF
                                                sum += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
                                                count++
                                            }
                                        }
                                        if (count > 0) avgLum = (sum / count).toFloat()
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "backdropLum sample error: ${t.message}")
                        } finally {
                            try { swBmp?.recycle() } catch (_: Throwable) {}
                            try { hwBmp?.recycle() } catch (_: Throwable) {}
                            try { hb?.close() } catch (_: Throwable) {}
                        }
                        onResult(avgLum)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (done.compareAndSet(false, true)) {
                            mainHandler.removeCallbacks(timeoutRunnable)
                            Log.d(TAG, "backdropLum failed errorCode=$errorCode")
                            onResult(null)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            if (done.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                Log.w(TAG, "backdropLum threw: ${t.message}")
                onResult(null)
            }
        }
    }

    private fun resolveAccessibilityService(wm: WindowManager?): AccessibilityService? {
        try {
            val cls = DockAccessibilityService::class.java
            for (name in arrayOf("current", "instance", "getInstance", "service")) {
                val m = runCatching { cls.getMethod(name) }.getOrNull() ?: continue
                if (Modifier.isStatic(m.modifiers)) {
                    val v = runCatching { m.invoke(null) }.getOrNull()
                    if (v is AccessibilityService) return v
                }
            }
            for (name in arrayOf("instance", "sInstance", "INSTANCE", "current")) {
                val f = runCatching { cls.getDeclaredField(name) }.getOrNull() ?: continue
                f.isAccessible = true
                if (Modifier.isStatic(f.modifiers)) {
                    val v = runCatching { f.get(null) }.getOrNull()
                    if (v is AccessibilityService) return v
                }
            }
        } catch (_: Throwable) {
        }
        // 回退：尝试从 activeWm (WindowManagerImpl) 提取底层 Context
        if (wm != null) {
            try {
                var c: Class<*>? = wm.javaClass
                while (c != null) {
                    val cur = c
                    val f = runCatching { cur.getDeclaredField("mContext") }.getOrNull()
                    if (f != null) {
                        f.isAccessible = true
                        val ctx = f.get(wm)
                        if (ctx is AccessibilityService) return ctx
                        break
                    }
                    c = cur.superclass
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }
}
