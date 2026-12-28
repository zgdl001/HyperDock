package com.hyperdock.app

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * 应用屏蔽与系统隐藏过滤管理（V1.6 精准低开销版）：
 *  1) 手动屏蔽特定应用（blocked_packages）：最近应用 / 全部应用 / 搜索同步隐藏；
 *  2) 自动过滤系统隐藏与停用应用（hide_system_hidden_apps，默认开启）：
 *     - 精准读取澎湃 OS 4 真实隐藏应用键：secure 表 `miui_home_hide_app_list`
 *       （优先免 Root 直读 ContentResolver，读不到再降级 Root Shell，耗时 < 20ms）；
 *     - 叠加 `pm list packages -d` 过滤已停用/冻结应用；
 *     - 已移除重型 `dumpsys package packages` 全机文本扫描，大幅降低后台刷新内存与 CPU 峰值。
 */
object AppFilterManager {

    private const val TAG = "HyperDock"
    private const val PREFS = "hyperdock_prefs"
    private const val KEY_BLOCKED_PKGS = "blocked_packages"
    private const val KEY_HIDE_SYSTEM_HIDDEN = "hide_system_hidden_apps"
    private const val KEY_MIUI_HIDE_LIST = "miui_home_hide_app_list"
    private const val HIDDEN_REFRESH_MIN_MS = 30_000L

    @Volatile
    private var initialized = false

    @Volatile
    private var manualBlocked: Set<String> = emptySet()

    @Volatile
    private var systemHidden: Set<String> = emptySet()

    @Volatile
    private var hideSystemHidden: Boolean = true

    @Volatile
    private var lastSystemProbeAt = 0L

    // 精准解析澎湃 OS 4 格式：[{com.miui.voiceassist/MainActivity},{pkg/cls}] 或纯包名列表
    private val miuiHidePkgRegex = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)(?:/[^{},\s\]]*)?""")

    @JvmStatic
    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            manualBlocked = sp.getStringSet(KEY_BLOCKED_PKGS, emptySet())?.toSet() ?: emptySet()
            hideSystemHidden = sp.getBoolean(KEY_HIDE_SYSTEM_HIDDEN, true)
            initialized = true
        }
    }

    /** O(1) 无锁判定：该包名是否应从 Dock / 全部应用 / 搜索中隐藏。 */
    @JvmStatic
    fun isFiltered(pkg: String): Boolean {
        if (pkg in manualBlocked) return true
        if (hideSystemHidden && pkg in systemHidden) return true
        return false
    }

    @JvmStatic
    fun isFiltered(context: Context, pkg: String): Boolean {
        init(context)
        return isFiltered(pkg)
    }

    @JvmStatic
    fun isBlockedManually(context: Context, pkg: String): Boolean {
        init(context)
        return pkg in manualBlocked
    }

    @JvmStatic
    fun isSystemHidden(pkg: String): Boolean = pkg in systemHidden

    @JvmStatic
    fun getManualBlocked(context: Context): Set<String> {
        init(context)
        return manualBlocked
    }

    @JvmStatic
    fun getSystemHidden(): Set<String> = systemHidden

    @JvmStatic
    fun isHideSystemHiddenEnabled(context: Context): Boolean {
        init(context)
        return hideSystemHidden
    }

    @JvmStatic
    fun setHideSystemHiddenEnabled(context: Context, enabled: Boolean) {
        init(context)
        hideSystemHidden = enabled
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HIDE_SYSTEM_HIDDEN, enabled).apply()
    }

    @JvmStatic
    fun setBlocked(context: Context, pkg: String, blocked: Boolean) {
        init(context)
        val next = HashSet(manualBlocked)
        val changed = if (blocked) next.add(pkg) else next.remove(pkg)
        if (!changed) return
        manualBlocked = next
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_BLOCKED_PKGS, next).apply()
    }

    @JvmStatic
    fun clearManualBlocked(context: Context) {
        init(context)
        if (manualBlocked.isEmpty()) return
        manualBlocked = emptySet()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_BLOCKED_PKGS, emptySet()).apply()
    }

    /**
     * 后台线程调用：读取澎湃 OS 4 隐藏应用清单与停用包（带 30 秒冷却，轻量无全机 dumpsys）。
     */
    @Synchronized
    fun refreshSystemHiddenApps(context: Context, force: Boolean = false) {
        init(context)
        if (!hideSystemHidden) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSystemProbeAt < HIDDEN_REFRESH_MIN_MS) return

        val found = HashSet<String>()
        val selfPkg = context.packageName

        // 1) 优先零开销直接读取 Settings.Secure.miui_home_hide_app_list
        var miuiRaw: String? = try {
            Settings.Secure.getString(context.applicationContext.contentResolver, KEY_MIUI_HIDE_LIST)
        } catch (_: Throwable) {
            null
        }

        // 2) 通过常驻 RootShell 轻量读取已停用包，必要时补读 secure 键
        val cmd = if (miuiRaw == null) {
            "echo '===HIDE==='; settings get secure $KEY_MIUI_HIDE_LIST 2>/dev/null; " +
                "echo '===DISABLED==='; pm list packages -d 2>/dev/null"
        } else {
            "echo '===DISABLED==='; pm list packages -d 2>/dev/null"
        }
        val raw = try {
            RootShell.execTimed(cmd, 1500L)
        } catch (_: Throwable) {
            null
        }

        if (!miuiRaw.isNullOrBlank() && miuiRaw != "null") {
            parseMiuiHideList(miuiRaw, found)
        }

        if (raw != null) {
            var section = ""
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed == "null") continue
                when (trimmed) {
                    "===HIDE===" -> { section = "HIDE"; continue }
                    "===DISABLED===" -> { section = "DISABLED"; continue }
                }
                when (section) {
                    "HIDE" -> parseMiuiHideList(trimmed, found)
                    "DISABLED" -> {
                        if (trimmed.startsWith("package:")) {
                            val pkg = trimmed.removePrefix("package:").trim()
                            if (pkg.contains('.')) found.add(pkg)
                        }
                    }
                }
            }
        }

        found.remove(selfPkg)
        systemHidden = found
        lastSystemProbeAt = now
        Log.i(TAG, "AppFilter refreshed: systemHidden=${found.size}, manualBlocked=${manualBlocked.size}")
    }

    private fun parseMiuiHideList(text: String, out: MutableSet<String>) {
        for (m in miuiHidePkgRegex.findAll(text)) {
            val pkg = m.groupValues[1]
            if (pkg.contains('.') && !pkg.startsWith("android.settings")) {
                out.add(pkg)
            }
        }
    }
}
