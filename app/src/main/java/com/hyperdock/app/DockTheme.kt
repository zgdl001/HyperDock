package com.hyperdock.app

import android.content.Context
import android.content.res.Configuration

/**
 * HyperDock V2.5.2 极简 2 档材质与独立双层配置：
 *  - 主题模式：跟随系统 / 深色 / 浅色
 *  - 排版：专精 5 列大图标（58dp）+ 悬浮磨砂玻璃底栏（主窗与内部按钮各自独立选择，共 4 种组合）：
 *      1) solid   — 固色：100% 不透明纯色（0xFF...），零模糊零折射，极致省电
 *      2) frosted — 磨砂玻璃（默认）：主窗 blur=50(175px) / tint=10% / topRim=22%；浮标 blur=31 / tint=0% / sat=1.55 / refract=0 / disp=0.6 / rim=12%
 */
object DockTheme {

    const val PREFS = "hyperdock_prefs"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_KEYBOARD_T9 = "search_keyboard_t9"
    const val TOP_SHEET_RADIUS_DP = 28f
    const val KEY_SEARCH_OTHER_SHORTCUTS = "search_other_shortcuts"

    fun searchOtherShortcuts(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SEARCH_OTHER_SHORTCUTS, false)

    fun setSearchOtherShortcuts(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SEARCH_OTHER_SHORTCUTS, enabled).apply()
    }
    const val KEY_GLASS_STYLE = "glass_style"

    const val KEY_PANEL_STYLE = "panel_material_style"
    const val KEY_BUTTON_STYLE = "button_material_style"
    const val KEY_GRID_COLUMNS = "grid_columns"

    const val MODE_SYSTEM = "system"
    const val MODE_DARK = "dark"
    const val MODE_LIGHT = "light"

    // V2.1 精简 3 档材质
    const val STYLE_SOLID = "solid"
    const val STYLE_FROSTED = "frosted"
    const val STYLE_GLASS = STYLE_FROSTED

    // 引擎标识
    const val ENGINE_A_BLUR = "engine_a"
    const val ENGINE_B_AGSL = "engine_b"

    // 旧版常量兼容别名（防止外部文件引用报错）
    const val STYLE_HYPER_DRAWER = STYLE_FROSTED
    const val STYLE_BLUR = STYLE_FROSTED
    const val STYLE_STANDARD_GLASS = STYLE_GLASS
    const val STYLE_CLEAR_GLASS = STYLE_GLASS
    const val STYLE_SOFT_GLASS = STYLE_GLASS
    const val STYLE_PURE = STYLE_SOLID

    val ALL_STYLES = arrayOf(
        STYLE_SOLID,
        STYLE_FROSTED
    )

    /** 单个表面（主窗口 / 内部浮标 / 搜索面板）的光学与边界绘制规格 */
    data class SurfaceSpec(
        val style: String,
        val engine: String,
        val blurRadiusPx: Int,
        val fillColor: Int,
        val scrimColor: Int,
        val highlightColor: Int,
        val highlightBottomColor: Int,
        val highlightRatio: Float,
        val outerHairlineColor: Int,
        val outerHairlineWidthDp: Float,
        val strokeTopColor: Int,
        val strokeBottomColor: Int,
        val strokeWidthDp: Float,
        val topShadowAlpha: Int,
        val needsTextShadow: Boolean,
        val textShadowColor: Int,
        // AGSL 液态玻璃折射参数
        val glassRefractionDp: Float = 0f,
        val glassEdgeWidthDp: Float = 0f,
        val glassDispersionDp: Float = 0f,
        val glassFrostMix: Float = 0f,
        val glassRimStrength: Float = 0f,
        val glassPrismStrength: Float = 0f,
        // V2.0/V2.1 面板内实时 GPU RenderNode 浮标参数
        val lensBlurRadiusPx: Float = 24f,
        val lensSaturation: Float = 1.79f,
        val lensInnerGlow: Float = 0.04f,
        val lensShadowAlpha: Float = 0.28f,
        val specularRimAlpha: Float = 0.60f,
        val specularRimWidthDp: Float = 0.25f
    ) {
        val isEngineB: Boolean get() = engine == ENGINE_B_AGSL
        val wantsBlur: Boolean get() = blurRadiusPx > 0
        val isGlassLike: Boolean get() = false
    }

    data class Palette(
        val isDark: Boolean,
        val panelStyle: String,
        val buttonStyle: String,
        val gridColumns: Int,
        val panelSurface: SurfaceSpec,
        val buttonSurface: SurfaceSpec,
        val searchSurface: SurfaceSpec,
        val allowIndependentButtonBlur: Boolean,
        val needsLiquidGlassBackdrop: Boolean,
        val panelBg: Int,
        val panelHighlight: Int,
        val panelSheenBottom: Int,
        val panelStroke: Int,
        val panelStrokeTop: Int,
        val panelStrokeBottom: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textMuted: Int,
        /** 底部悬浮按钮（设置齿轮 + 搜索放大镜）柔和前景 tint */
        val floatingIconColor: Int,
        /** 底部悬浮搜索胶囊文字颜色 */
        val floatingPlaceholderColor: Int,
        val accent: Int,
        val accentBg: Int,
        val pressedBg: Int,
        val divider: Int,
        val handleBar: Int,
        val iconFallbackBg: Int,
        val inputBg: Int,
        val kbPanelBg: Int,
        val keyBg: Int,
        val keyFuncBg: Int,
        val keyPressedBg: Int,
        val keyStroke: Int,
        val keyShadow: Int,
        val goBtnDisabledBg: Int
    ) {
        val glassStyle: String get() = panelStyle
        val materialStyle: String get() = panelStyle
        val blurRadiusPx: Int get() = panelSurface.blurRadiusPx
        val dimAmount: Float get() = 0f
        val isSoftGlass: Boolean get() = panelSurface.isGlassLike
        val wantsBlur: Boolean get() = panelSurface.wantsBlur
    }

    val DARK: Palette = buildPalette(
        isDark = true,
        panelStyle = STYLE_SOLID,
        buttonStyle = STYLE_SOLID,
        systemBlurOk = false
    )

    val LIGHT: Palette = buildPalette(
        isDark = false,
        panelStyle = STYLE_SOLID,
        buttonStyle = STYLE_SOLID,
        systemBlurOk = false
    )

    @JvmStatic
    fun isLiquidGlassStyle(@Suppress("UNUSED_PARAMETER") style: String): Boolean = false

    /** 兼容迁移旧版 5 档存档值到 V2.1 精简 3 档 */
    @JvmStatic
    fun normalizeStyle(raw: String?, fallback: String): String = when (raw) {
        STYLE_SOLID, "pure" -> STYLE_SOLID
        STYLE_FROSTED, "glass", "hyper_drawer", "blur", "standard_glass", "clear_glass", "soft_glass" -> STYLE_FROSTED
        else -> fallback
    }

    @JvmStatic
    fun styleDisplayName(style: String): String = when (normalizeStyle(style, STYLE_FROSTED)) {
        STYLE_SOLID -> "固色"
        STYLE_FROSTED -> "磨砂玻璃"
        else -> "磨砂玻璃"
    }

    @JvmStatic
    fun getMode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, MODE_SYSTEM) ?: MODE_SYSTEM

    @JvmStatic
    fun setMode(context: Context, mode: String) {
        val safe = if (mode == MODE_DARK || mode == MODE_LIGHT) mode else MODE_SYSTEM
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME_MODE, safe).apply()
    }

    @JvmStatic
    fun getPanelStyle(context: Context): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return normalizeStyle(sp.getString(KEY_PANEL_STYLE, null), STYLE_FROSTED)
    }

    @JvmStatic
    fun setPanelStyle(context: Context, style: String) {
        val safe = normalizeStyle(style, STYLE_FROSTED)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PANEL_STYLE, safe).apply()
    }

    @JvmStatic
    fun getButtonStyle(context: Context): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return normalizeStyle(sp.getString(KEY_BUTTON_STYLE, null), STYLE_FROSTED)
    }

    @JvmStatic
    fun setButtonStyle(context: Context, style: String) {
        val safe = normalizeStyle(style, STYLE_FROSTED)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_BUTTON_STYLE, safe).apply()
    }

    @JvmStatic
    fun getGridColumns(@Suppress("UNUSED_PARAMETER") context: Context): Int = 5

    @JvmStatic
    fun setGridColumns(context: Context, @Suppress("UNUSED_PARAMETER") cols: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_GRID_COLUMNS, 5).apply()
    }

    @JvmStatic
    fun getGlassStyle(context: Context): String = getPanelStyle(context)

    @JvmStatic
    fun setGlassStyle(context: Context, style: String) = setPanelStyle(context, style)

    @JvmStatic
    fun getMaterialStyle(context: Context): String = getPanelStyle(context)

    @JvmStatic
    fun setMaterialStyle(context: Context, style: String) = setPanelStyle(context, style)

    @JvmStatic
    fun isKeyboardT9(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_KEYBOARD_T9, false)

    @JvmStatic
    fun setKeyboardT9(context: Context, t9: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_KEYBOARD_T9, t9).apply()
    }

    @JvmStatic
    fun resolve(
        context: Context,
        config: Configuration = context.resources.configuration,
        overrideIsDark: Boolean? = null
    ): Palette {
        val isDark = when (getMode(context)) {
            MODE_DARK -> true
            MODE_LIGHT -> false
            else -> overrideIsDark
                ?: ((config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
        }
        val pStyle = getPanelStyle(context)
        val bStyle = getButtonStyle(context)
        val sysBlurOk = GlassBlurHelper.isSystemBlurEnabled(context)
        return buildPalette(isDark, pStyle, bStyle, sysBlurOk)
    }

    private fun buildPalette(
        isDark: Boolean,
        panelStyle: String,
        buttonStyle: String,
        systemBlurOk: Boolean
    ): Palette {
        val panelSpec = buildPanelSurface(isDark, panelStyle, systemBlurOk)
        val allowIndepBtnBlur = systemBlurOk &&
            panelStyle == STYLE_SOLID &&
            blurRadiusForStyle(buttonStyle, isButton = true) > 0
        val buttonSpec = buildButtonSurface(isDark, buttonStyle, panelStyle, allowIndepBtnBlur)
        val searchSpec = buildSearchSurface(isDark, panelStyle, systemBlurOk)
        val needsBackdrop = panelSpec.isEngineB || searchSpec.isEngineB

        val blurActive = panelSpec.wantsBlur
        val isGlass = false

        return if (isDark) {
            Palette(
                isDark = true,
                panelStyle = panelStyle,
                buttonStyle = buttonStyle,
                gridColumns = 5,
                panelSurface = panelSpec,
                buttonSurface = buttonSpec,
                searchSurface = searchSpec,
                allowIndependentButtonBlur = allowIndepBtnBlur,
                needsLiquidGlassBackdrop = needsBackdrop,
                panelBg = panelSpec.fillColor,
                panelHighlight = panelSpec.highlightColor,
                panelSheenBottom = panelSpec.highlightBottomColor,
                panelStroke = panelSpec.strokeTopColor,
                panelStrokeTop = panelSpec.strokeTopColor,
                panelStrokeBottom = panelSpec.strokeBottomColor,
                textPrimary = 0xFFF5F8FF.toInt(),
                textSecondary = if (isGlass) 0xFFD9E3F5.toInt() else 0xFFC0CEE4.toInt(),
                textMuted = if (isGlass) 0xFFA4B6D1.toInt() else 0xFF8394B0.toInt(),
                floatingIconColor = 0xEBF5F8FF.toInt(),
                floatingPlaceholderColor = 0xD4F5F8FF.toInt(),
                accent = 0xFF4C9AFF.toInt(),
                accentBg = 0x424C9AFF,
                pressedBg = 0x34FFFFFF,
                divider = 0x24FFFFFF,
                handleBar = 0x52FFFFFF,
                iconFallbackBg = 0x36FFFFFF,
                inputBg = when {
                    panelStyle == STYLE_SOLID -> 0xFF202636.toInt()
                    isGlass -> 0x7A161B28.toInt()
                    blurActive -> 0x9E202738.toInt()
                    else -> 0xB81E2434.toInt()
                },
                kbPanelBg = searchSpec.fillColor,
                keyBg = when {
                    panelStyle == STYLE_SOLID -> 0xFF2B3245.toInt()
                    blurActive -> 0xA6303B4B.toInt()
                    else -> 0x963D485A.toInt()
                },
                keyFuncBg = when {
                    panelStyle == STYLE_SOLID -> 0xFF1F2434.toInt()
                    blurActive -> 0xAD202B3C.toInt()
                    else -> 0x781F2536.toInt()
                },
                keyPressedBg = if (panelStyle == STYLE_SOLID) 0xFF465373.toInt() else 0xC04B5B75.toInt(),
                keyStroke = if (panelStyle == STYLE_SOLID) 0x30FFFFFF else 0x28FFFFFF,
                keyShadow = if (panelStyle == STYLE_SOLID) 0x48000000 else 0x15000000,
                goBtnDisabledBg = if (panelStyle == STYLE_SOLID) 0xFF242A3B.toInt() else 0x84242A3B.toInt()
            )
        } else {
            Palette(
                isDark = false,
                panelStyle = panelStyle,
                buttonStyle = buttonStyle,
                gridColumns = 5,
                panelSurface = panelSpec,
                buttonSurface = buttonSpec,
                searchSurface = searchSpec,
                allowIndependentButtonBlur = allowIndepBtnBlur,
                needsLiquidGlassBackdrop = needsBackdrop,
                panelBg = panelSpec.fillColor,
                panelHighlight = panelSpec.highlightColor,
                panelSheenBottom = panelSpec.highlightBottomColor,
                panelStroke = panelSpec.strokeTopColor,
                panelStrokeTop = panelSpec.strokeTopColor,
                panelStrokeBottom = panelSpec.strokeBottomColor,
                textPrimary = 0xFF141820.toInt(),
                textSecondary = if (isGlass) 0xFF2B3444.toInt() else 0xFF4E5768.toInt(),
                textMuted = if (isGlass) 0xFF566074.toInt() else 0xFF818B9C.toInt(),
                // V2.1 浅色模式柔和石板灰，避免纯黑齿轮/放大镜过重刺眼
                floatingIconColor = 0xCC2C323D.toInt(),
                floatingPlaceholderColor = 0xA82C323D.toInt(),
                accent = 0xFF2B7BFF.toInt(),
                accentBg = 0x262B7BFF,
                pressedBg = 0x18000000,
                divider = 0x1E000000,
                handleBar = 0x3D000000,
                iconFallbackBg = 0x16000000,
                inputBg = when {
                    panelStyle == STYLE_SOLID -> 0xFFFFFFFF.toInt()
                    isGlass -> 0x7AFFFFFF.toInt()
                    blurActive -> 0xA8FFFFFF.toInt()
                    else -> 0xB8FFFFFF.toInt()
                },
                kbPanelBg = searchSpec.fillColor,
                keyBg = when {
                    panelStyle == STYLE_SOLID -> 0xFFFFFFFF.toInt()
                    blurActive -> 0x80FFFFFF.toInt()
                    else -> 0x99FFFFFF.toInt()
                },
                keyFuncBg = when {
                    panelStyle == STYLE_SOLID -> 0xFFD4D9E3.toInt()
                    blurActive -> 0x82D6DDE9.toInt()
                    else -> 0x70C9D1E0.toInt()
                },
                keyPressedBg = if (panelStyle == STYLE_SOLID) 0xFFCBD5EA.toInt() else 0xB0CBD5EA.toInt(),
                keyStroke = if (panelStyle == STYLE_SOLID) 0x24000000 else 0x1D243249,
                keyShadow = if (panelStyle == STYLE_SOLID) 0x22000000 else 0x0D000000,
                goBtnDisabledBg = if (panelStyle == STYLE_SOLID) 0xFFDCE1EA.toInt() else 0x78CED7E4.toInt()
            )
        }
    }

    /** 引擎 A 实时硬件模糊半径（K60 560dpi：36*3.5=126px，22*3.5=77px） */
    private fun blurRadiusForStyle(style: String, isButton: Boolean): Int = when (style) {
        STYLE_FROSTED -> if (isButton) 109 else 175
        else -> 0
    }

    private fun buildPanelSurface(isDark: Boolean, style: String, systemBlurOk: Boolean): SurfaceSpec {
        val r = if (systemBlurOk) blurRadiusForStyle(style, isButton = false) else 0
        val blurOn = r > 0
        return if (isDark) {
            when (style) {
                // 固色：100% 不透明纯色，极致省电
                STYLE_SOLID -> SurfaceSpec(
                    style = STYLE_SOLID,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = 0,
                    fillColor = 0xFF151924.toInt(),
                    scrimColor = 0,
                    highlightColor = 0x10FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.16f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x1EFFFFFF,
                    strokeBottomColor = 0x14FFFFFF,
                    strokeWidthDp = 0.9f,
                    topShadowAlpha = 0x22,
                    needsTextShadow = false,
                    textShadowColor = 0
                )
                // 磨砂玻璃（默认）：mainBlur=50(175px), mainDarkTint=10%(0x1A10141E), topRim=22%(0x38FFFFFF)
                else -> SurfaceSpec(
                    style = STYLE_FROSTED,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = r,
                    fillColor = if (blurOn) 0x470C1018 else 0xEE151924.toInt(),
                    scrimColor = 0,
                    highlightColor = 0,
                    highlightBottomColor = 0,
                    highlightRatio = 0f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x38FFFFFF, // 22% 精致单高光边
                    strokeBottomColor = 0x12FFFFFF,
                    strokeWidthDp = 0.9f,
                    topShadowAlpha = 0x1A,
                    needsTextShadow = true,
                    textShadowColor = 0x8C000000.toInt()
                )
            }
        } else {
            when (style) {
                STYLE_SOLID -> SurfaceSpec(
                    style = STYLE_SOLID,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = 0,
                    fillColor = 0xFFF4F6FA.toInt(),
                    scrimColor = 0,
                    highlightColor = 0x52FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.16f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0xE6FFFFFF.toInt(),
                    strokeBottomColor = 0x1E000000,
                    strokeWidthDp = 0.95f,
                    topShadowAlpha = 0x1A,
                    needsTextShadow = false,
                    textShadowColor = 0
                )
                // 磨砂玻璃（默认）：mainBlur=50(175px), mainLightTint=10%(0x1AFFFFFF), topRim=22%(0xE0FFFFFF)
                else -> SurfaceSpec(
                    style = STYLE_FROSTED,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = r,
                    fillColor = if (blurOn) 0x47FFFFFF else 0xF4F6F9FD.toInt(),
                    scrimColor = 0,
                    highlightColor = 0,
                    highlightBottomColor = 0,
                    highlightRatio = 0f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x240F172A, // ~14% 柔和冷灰暗边，沿圆角渐隐至全透明
                    strokeBottomColor = 0x18FFFFFF,
                    strokeWidthDp = 0.95f,
                    topShadowAlpha = 0x14,
                    needsTextShadow = true,
                    textShadowColor = 0x8AFFFFFF.toInt()
                )
            }
        }
    }

    /**
     * 底部悬浮按钮（搜索大胶囊 + 设置正圆）的独立 3 档光学规格：
     *  - solid   — 100% 不透明实体纯色
     *  - frosted — 实测调参器黄金值：blur=24, tint=9%, sat=1.79f, refract=4, rim=60%, innerGlow=4%, shadow=28%
     *  - glass   — Salt Player 高透液态玻璃：blur=11, tint=6%, sat=1.90f, refract=12, rim=72%, innerGlow=10%, shadow=24%
     */
    private fun buildButtonSurface(
        isDark: Boolean,
        buttonStyle: String,
        panelStyle: String,
        independentBlurActive: Boolean
    ): SurfaceSpec {
        val r = if (independentBlurActive) blurRadiusForStyle(buttonStyle, isButton = true) else 0
        val onSolidPanel = panelStyle == STYLE_SOLID
        return if (isDark) {
            when (buttonStyle) {
                STYLE_SOLID -> SurfaceSpec(
                    style = STYLE_SOLID,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = 0,
                    fillColor = if (onSolidPanel) 0xFF252C3D.toInt() else 0xFF222838.toInt(),
                    scrimColor = 0,
                    highlightColor = 0x14FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.22f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x3AFFFFFF,
                    strokeBottomColor = 0x18FFFFFF,
                    strokeWidthDp = 0.85f,
                    topShadowAlpha = 0,
                    needsTextShadow = false,
                    textShadowColor = 0,
                    lensShadowAlpha = 0.24f,
                    specularRimAlpha = 0.30f,
                    specularRimWidthDp = 0.5f
                )
                // 磨砂玻璃（默认）：btnBlur=31, btnDarkTint=0%, btnSat=155%, btnRefract=0, btnDispersion=0.6, btnRim=12%
                else -> SurfaceSpec(
                    style = STYLE_FROSTED,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = r,
                    fillColor = 0x330C1018, // 20% 柔和深石板薄纱，避免亮色图标刺眼穿透
                    scrimColor = 0,
                    highlightColor = 0x00FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.24f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x1FFFFFFF, // 12% 轻柔高光边
                    strokeBottomColor = 0x0AFFFFFF,
                    strokeWidthDp = 0.8f,
                    topShadowAlpha = 0,
                    needsTextShadow = true,
                    textShadowColor = 0x70000000,
                    glassRefractionDp = 0f,
                    glassEdgeWidthDp = 18f,
                    glassDispersionDp = 0.6f,
                    lensBlurRadiusPx = 31f,
                    lensSaturation = 1.35f,
                    lensInnerGlow = 0.04f,
                    lensShadowAlpha = 0.22f,
                    specularRimAlpha = 0.12f,
                    specularRimWidthDp = 0.35f
                )
            }
        } else {
            when (buttonStyle) {
                STYLE_SOLID -> SurfaceSpec(
                    style = STYLE_SOLID,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = 0,
                    fillColor = 0xFFFFFFFF.toInt(),
                    scrimColor = 0,
                    highlightColor = 0x44FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.20f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0xF0FFFFFF.toInt(),
                    strokeBottomColor = 0x1A000000,
                    strokeWidthDp = 0.85f,
                    topShadowAlpha = 0,
                    needsTextShadow = false,
                    textShadowColor = 0,
                    lensShadowAlpha = 0.14f,
                    specularRimAlpha = 0.45f,
                    specularRimWidthDp = 0.5f
                )
                // 磨砂玻璃（默认）：btnBlur=31, btnLightTint=0%, btnSat=155%, btnRefract=0, btnDispersion=0.6, btnRim=12%
                else -> SurfaceSpec(
                    style = STYLE_FROSTED,
                    engine = ENGINE_A_BLUR,
                    blurRadiusPx = r,
                    fillColor = 0x2EFFFFFF, // 18% 柔和纯白薄纱，让高饱和图标变温润
                    scrimColor = 0,
                    highlightColor = 0x00FFFFFF,
                    highlightBottomColor = 0x00FFFFFF,
                    highlightRatio = 0.24f,
                    outerHairlineColor = 0,
                    outerHairlineWidthDp = 0f,
                    strokeTopColor = 0x1FFFFFFF, // 12% 轻柔高光边
                    strokeBottomColor = 0x0AFFFFFF,
                    strokeWidthDp = 0.8f,
                    topShadowAlpha = 0,
                    needsTextShadow = false,
                    textShadowColor = 0x55FFFFFF,
                    glassRefractionDp = 0f,
                    glassEdgeWidthDp = 18f,
                    glassDispersionDp = 0.6f,
                    lensBlurRadiusPx = 31f,
                    lensSaturation = 1.35f,
                    lensInnerGlow = 0.04f,
                    lensShadowAlpha = 0.12f,
                    specularRimAlpha = 0.12f,
                    specularRimWidthDp = 0.35f
                )
            }
        }
    }

    /** 搜索面板跟随主窗口材质（键盘底板比卡片略实一点以保障打字辨识度；固色 100% 不透明） */
    private fun buildSearchSurface(isDark: Boolean, panelStyle: String, systemBlurOk: Boolean): SurfaceSpec {
        val base = buildPanelSurface(isDark, panelStyle, systemBlurOk)
        val kbFill = when {
            panelStyle == STYLE_SOLID -> if (isDark) 0xFF12151E.toInt() else 0xFFE8EAF0.toInt()
            base.wantsBlur -> if (isDark) 0x470C1018 else 0x47FFFFFF
            else -> if (isDark) 0xF8131722.toInt() else 0xF6F2F5FA.toInt()
        }
        return base.copy(fillColor = kbFill, outerHairlineColor = 0, outerHairlineWidthDp = 0f)
    }
}
