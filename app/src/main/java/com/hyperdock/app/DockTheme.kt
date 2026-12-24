package com.hyperdock.app

import android.content.Context
import android.content.res.Configuration

/**
 * HyperDock V1.5 统一调色板：跟随系统 / 深色 / 浅色。
 * 所有悬浮层 View（DockBarView / BottomActionBarView / AllAppsView / SearchPanelView）统一从此取色。
 */
object DockTheme {

    const val PREFS = "hyperdock_prefs"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_KEYBOARD_T9 = "search_keyboard_t9"

    const val MODE_SYSTEM = "system"
    const val MODE_DARK = "dark"
    const val MODE_LIGHT = "light"

    data class Palette(
        val isDark: Boolean,
        val panelBg: Int,
        val panelHighlight: Int,
        val panelStroke: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textMuted: Int,
        val accent: Int,
        val accentBg: Int,
        val pressedBg: Int,
        val divider: Int,
        val iconFallbackBg: Int,
        val inputBg: Int,
        val kbPanelBg: Int,
        val keyBg: Int,
        val keyFuncBg: Int,
        val keyPressedBg: Int,
        val keyStroke: Int,
        val goBtnDisabledBg: Int
    )

    val DARK = Palette(
        isDark = true,
        panelBg = 0xF2141722.toInt(),
        panelHighlight = 0x0DFFFFFF,
        panelStroke = 0x24FFFFFF,
        textPrimary = 0xFFEAF1FF.toInt(),
        textSecondary = 0xFF9FB2D0.toInt(),
        textMuted = 0xFF6C7C99.toInt(),
        accent = 0xFF4C9AFF.toInt(),
        accentBg = 0x334C9AFF,
        pressedBg = 0x2EFFFFFF,
        divider = 0x1FFFFFFF,
        iconFallbackBg = 0x33FFFFFF,
        inputBg = 0xFF202536.toInt(),
        kbPanelBg = 0xF512151E.toInt(),
        keyBg = 0xFF2A3042.toInt(),
        keyFuncBg = 0xFF1F2433.toInt(),
        keyPressedBg = 0xFF3E4863.toInt(),
        keyStroke = 0x1FFFFFFF,
        goBtnDisabledBg = 0xFF232838.toInt()
    )

    val LIGHT = Palette(
        isDark = false,
        panelBg = 0xF5F4F6FA.toInt(),
        panelHighlight = 0x66FFFFFF,
        panelStroke = 0x22000000,
        textPrimary = 0xFF1A1D24.toInt(),
        textSecondary = 0xFF565E6E.toInt(),
        textMuted = 0xFF8C95A6.toInt(),
        accent = 0xFF2B7BFF.toInt(),
        accentBg = 0x222B7BFF,
        pressedBg = 0x14000000,
        divider = 0x18000000,
        iconFallbackBg = 0x14000000,
        inputBg = 0xFFFFFFFF.toInt(),
        kbPanelBg = 0xF7E8EAF0.toInt(),
        keyBg = 0xFFFFFFFF.toInt(),
        keyFuncBg = 0xFFD2D6E0.toInt(),
        keyPressedBg = 0xFFCBD4E8.toInt(),
        keyStroke = 0x1A000000,
        goBtnDisabledBg = 0xFFDDE1E8.toInt()
    )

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
    fun isKeyboardT9(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_KEYBOARD_T9, false)

    @JvmStatic
    fun setKeyboardT9(context: Context, t9: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_KEYBOARD_T9, t9).apply()
    }

    @JvmStatic
    fun resolve(context: Context, config: Configuration = context.resources.configuration): Palette =
        when (getMode(context)) {
            MODE_DARK -> DARK
            MODE_LIGHT -> LIGHT
            else -> {
                val night = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
                if (night == Configuration.UI_MODE_NIGHT_YES) DARK else LIGHT
            }
        }
}
