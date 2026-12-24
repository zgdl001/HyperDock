package com.hyperdock.app

import android.content.Context
import android.util.Log

/**
 * 应用屏蔽与系统隐藏过滤管理（零第三方依赖，持久化于 hyperdock_prefs）：
 *  1) 手动屏蔽特定应用（blocked_packages）：全局生效（最近应用 / 全部应用 / 搜索结果同步隐藏）；
 *  2) 自动不显示系统隐藏/停用应用（hide_system_hidden_apps，默认开启）：
 *     - 过滤 Android 已停用/冻结应用（pm list packages -d / hidden=true）；
 *     - 多策略只读探测 HyperOS/MIUI 系统隐藏应用（反射 SecurityManager + Root 只读配置探测），
 *       失败静默降级不崩溃，所有读写在后台线程执行，前台查询为 O(1) 无锁内存命中。
 */
object AppFilterManager {

    private const val TAG = "HyperDock"
    private const val PREFS = "hyperdock_prefs"
    private const val KEY_BLOCKED_PKGS = "blocked_packages"
    private const val KEY_HIDE_SYSTEM_HIDDEN = "hide_system_hidden_apps"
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

    private val pkgRegex = Regex("[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+")
    private val xmlHidePkgRegex = Regex(
        "<package\\b[^>]*\\bname=\"([^\"]+)\"[^>]*\\b(?:hide|hidden|privacy|isHide|hideApp)=\"true\""
    )
    private val xmlHidePkgRevRegex = Regex(
        "<package\\b[^>]*\\b(?:hide|hidden|privacy|isHide|hideApp)=\"true\"[^>]*\\bname=\"([^\"]+)\""
    )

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
     * 后台线程调用：探测系统隐藏/停用应用列表（带 30 秒冷却）。
     * 严禁在 UI 线程调用。
     */
    @Synchronized
    fun refreshSystemHiddenApps(context: Context, force: Boolean = false) {
        init(context)
        if (!hideSystemHidden) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSystemProbeAt < HIDDEN_REFRESH_MIN_MS) return

        val found = HashSet<String>()
        val selfPkg = context.packageName

        // 策略 1：尝试反射小米/澎湃 SecurityManager（若系统允许当前 uid 访问）
        probeMiuiSecurityManager(context, found)

        // 策略 2：通过常驻 RootShell 单次批处理读取 Android 停用/隐藏包与 MIUI/HyperOS 常见隐藏配置
        probeViaRootShell(found)

        found.remove(selfPkg)
        systemHidden = found
        lastSystemProbeAt = now
        Log.i(TAG, "AppFilter refreshed: systemHidden=${found.size}, manualBlocked=${manualBlocked.size}")
    }

    private fun probeMiuiSecurityManager(context: Context, out: MutableSet<String>) {
        try {
            val sec = context.applicationContext.getSystemService("security") ?: return
            val cls = sec.javaClass
            val listMethodNames = arrayOf(
                "getPrivacyAppList",
                "getHiddenAppList",
                "getApplicationHideList"
            )
            for (name in listMethodNames) {
                try {
                    val m = cls.getMethod(name)
                    val res = m.invoke(sec)
                    if (res is Collection<*>) {
                        for (item in res) {
                            if (item is String && item.contains('.')) out.add(item)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun probeViaRootShell(out: MutableSet<String>) {
        val cmd = buildString {
            append("echo '===DISABLED==='; pm list packages -d 2>/dev/null; ")
            append("echo '===SETTINGS==='; ")
            append("settings get secure miui_hidden_apps 2>/dev/null; ")
            append("settings get secure hide_app_list 2>/dev/null; ")
            append("settings get system miui_hidden_apps 2>/dev/null; ")
            append("settings get secure privacy_apps 2>/dev/null; ")
            append("echo '===MIUIXML==='; ")
            append("grep -E 'hide=\"true\"|hidden=\"true\"|privacy=\"true\"|isHide=\"true\"' /data/system/users/0/miui-packages.xml 2>/dev/null; ")
            append("echo '===PMHIDDEN==='; ")
            append("dumpsys package packages 2>/dev/null | awk '/^  Package \\[/{p=\$2; gsub(/[\\[\\]]/,\"\",p)} /User 0:.*hidden=true/{if(p!=\"\") print p}'")
        }
        val raw = try {
            RootShell.execTimed(cmd, 2000L)
        } catch (_: Throwable) {
            null
        } ?: return

        var section = ""
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed == "null") continue
            when (trimmed) {
                "===DISABLED===" -> { section = "DISABLED"; continue }
                "===SETTINGS===" -> { section = "SETTINGS"; continue }
                "===MIUIXML===" -> { section = "MIUIXML"; continue }
                "===PMHIDDEN===" -> { section = "PMHIDDEN"; continue }
            }
            when (section) {
                "DISABLED" -> {
                    if (trimmed.startsWith("package:")) {
                        val pkg = trimmed.removePrefix("package:").trim()
                        if (pkg.contains('.')) out.add(pkg)
                    }
                }
                "SETTINGS" -> {
                    for (m in pkgRegex.findAll(trimmed)) {
                        val pkg = m.value
                        if (!pkg.startsWith("android.settings")) out.add(pkg)
                    }
                }
                "MIUIXML" -> {
                    xmlHidePkgRegex.find(trimmed)?.groupValues?.get(1)?.let { out.add(it) }
                    xmlHidePkgRevRegex.find(trimmed)?.groupValues?.get(1)?.let { out.add(it) }
                }
                "PMHIDDEN" -> {
                    if (trimmed.contains('.') && !trimmed.contains(' ')) out.add(trimmed)
                }
            }
        }
    }
}
