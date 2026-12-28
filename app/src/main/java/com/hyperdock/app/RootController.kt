package com.hyperdock.app

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import android.util.LruCache

/**
 * 最近任务解析 + 有界应用元数据缓存。
 *
 * <p>HyperOS 4.0 格式（K60 / OS4.0.2.0 / API 37 实测）：
 * <pre>
 * * Recent #0: Task{dfdec58 #18583 type=standard A=10273:io.github.yishisanren.dualp}
 * * Recent #4: Task{6760161 #18574 type=undefined I=com.google.android.apps.bard/.shellactivity.BardEntryPointActivity}
 * </pre>
 *
 * <p>内存优化：图标 + label 走有界 {@link LruCache}（最多缓存 48 个应用），
 * 并在系统低内存回调时主动裁剪，避免长期驻留后 Drawable 越积越多。
 */
object RootController {

    const val TAG = "HyperDock"
    private const val SPLIT = "__HD_SPLIT__"
    private const val META_CACHE_MAX = 28
    private const val NON_LAUNCHABLE_MAX = 128

    /** 不显示在 Dock：自身、桌面、状态栏、权限控制器 */
    private val BLACKLIST = linkedSetOf(
        "com.hyperdock.app",
        "com.miui.home",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.miui.securitycenter"
    )

    private val PKG_PATTERN = Regex("(?:A=\\d+:|I=)([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)")
    private val TASK_PATTERN = Regex("Task\\{[0-9a-fA-F]+ #(\\d+)")
    private val FG_PATTERN = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")

    private const val CMD_ONE_SHOT =
        "dumpsys activity recents | grep \"Recent #\" | head -n 80; " +
                "echo $SPLIT; " +
                "dumpsys activity activities | grep -m1 -E \"topResumedActivity|mResumedActivity\""

    data class RecentApp(
        val pkg: String,
        val label: String,
        val component: ComponentName,
        val icon: Drawable?,
        /** 真实 taskId；解析不到为 -1（小窗靠它） */
        val taskId: Int = -1
    )

    private data class Meta(val label: String, val component: ComponentName, val icon: Drawable?)

    // 有界 LRU 缓存：防止长期驻留后 Drawable 无限增长
    private val metaCache = LruCache<String, Meta>(META_CACHE_MAX)
    private val nonLaunchable = HashSet<String>()

    @Volatile
    private var cache: List<RecentApp> = emptyList()

    @Volatile
    private var cacheAt = 0L

    fun cached(): List<RecentApp> = cache

    fun cacheAgeMs(): Long = if (cacheAt == 0L) Long.MAX_VALUE else System.currentTimeMillis() - cacheAt

    /** 系统低内存时释放多余图标缓存（保留当前可见列表所需） */
    fun trimMemory() {
        synchronized(metaCache) {
            metaCache.trimToSize(10)
            if (nonLaunchable.size > 64) nonLaunchable.clear()
        }
        Log.i(TAG, "RootController metaCache trimmed")
    }

    // ---------------------------------------------------------------- Root

    fun hasRoot(): Boolean = RootShell.hasRoot()

    fun requestRoot(): Boolean = RootShell.requestRoot()

    fun exec(cmd: String): String = RootShell.exec(cmd)

    fun run(cmd: String): Boolean = RootShell.run(cmd)

    // ---------------------------------------------------------------- 刷新

    /** 前台包名，单独调用（分屏前置校验 / 诊断用） */
    fun foregroundPackage(): String? {
        val out = exec("dumpsys activity activities | grep -m1 -E \"topResumedActivity|mResumedActivity\"")
        return FG_PATTERN.find(out)?.groupValues?.get(1)
    }

    /**
     * 拉一次最近任务并刷新缓存，返回结果。
     */
    fun refresh(context: Context, limit: Int = 60): List<RecentApp> {
        val raw = RootShell.execTimed(CMD_ONE_SHOT, 1800L)
        if (raw.isNullOrBlank()) {
            Log.w(TAG, "refresh: su 无输出，保留旧缓存（age=${cacheAgeMs()}ms）")
            return cache
        }

        val parts = raw.split(SPLIT)
        val recentBlock = parts.getOrNull(0).orEmpty()
        val fgBlock = parts.getOrNull(1).orEmpty()
        val fg = FG_PATTERN.find(fgBlock)?.groupValues?.get(1)

        val rows = recentBlock.lineSequence()
            .filter { it.contains("Recent #") }
            .mapNotNull { line ->
                val pkg = PKG_PATTERN.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                val taskId = TASK_PATTERN.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                pkg to taskId
            }
            .toList()

        val out = ArrayList<RecentApp>(limit.coerceAtMost(64))
        val seen = HashSet<String>()
        for ((pkg, taskId) in rows) {
            if (pkg in BLACKLIST) continue
            if (AppFilterManager.isFiltered(context, pkg)) continue
            if (pkg == fg) continue
            if (!seen.add(pkg)) continue

            val meta = metaOf(context, pkg) ?: continue
            out.add(RecentApp(pkg, meta.label, meta.component, meta.icon, taskId))
            if (out.size >= limit) break
        }

        cache = out
        cacheAt = System.currentTimeMillis()
        Log.i(TAG, "refresh ok: fg=$fg apps=${out.size}")
        return out
    }

    /** 应用元数据（有界 LRU 缓存）。返回 null 表示不可从桌面启动，不该出现在 Dock 里。 */
    private fun metaOf(context: Context, pkg: String): Meta? {
        synchronized(metaCache) {
            metaCache.get(pkg)?.let { return it }
            if (pkg in nonLaunchable) return null
        }

        val pm = context.packageManager
        val launch = try {
            pm.getLaunchIntentForPackage(pkg)
        } catch (t: Throwable) {
            Log.w(TAG, "getLaunchIntent($pkg) threw ${t.javaClass.simpleName}")
            null
        }
        val comp = launch?.component
        if (comp == null) {
            synchronized(metaCache) {
                if (nonLaunchable.size >= NON_LAUNCHABLE_MAX) nonLaunchable.clear()
                nonLaunchable.add(pkg)
            }
            return null
        }
        val label = try {
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
        } catch (t: Throwable) {
            pkg
        }
        val icon = try {
            pm.getApplicationIcon(pkg)
        } catch (t: Throwable) {
            null
        }
        val meta = Meta(label, comp, icon)
        synchronized(metaCache) {
            metaCache.put(pkg, meta)
        }
        return meta
    }

    /** 供 AllAppsView / SearchPanelView 按需复用有界 LRU 图标缓存，不解码全机图标 */
    fun iconOf(context: Context, pkg: String): Drawable? = metaOf(context, pkg)?.icon

    /** 不过滤当前前台包名，直查该包最新 taskId（修复冷门应用开小窗重试失败） */
    fun findTaskId(pkg: String): Int {
        val raw = RootShell.execTimed("dumpsys activity recents | grep \"Recent #\" | head -n 80", 1500L)
            ?: return -1
        for (line in raw.lineSequence()) {
            if (!line.contains("Recent #")) continue
            if (PKG_PATTERN.find(line)?.groupValues?.get(1) == pkg) {
                return TASK_PATTERN.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
        }
        return -1
    }

    // ---------------------------------------------------------------- 动作

    /**
     * 全屏秒切。优先 component 级 reorder-to-front（不重建 Activity），失败再用解析出的
     * 启动组件或 LAUNCHER 意图兜底；严禁调用 monkey（会触发系统 thawRotation 解除方向锁定）。
     */
    fun switchTo(context: Context, app: RecentApp): Boolean {
        val comp = "${app.component.packageName}/${app.component.className}"
        if (startWithReorder(comp, app.pkg, 380)) return true

        val resolved = resolveLauncherComponent(context, app.pkg)
        if (resolved != null && resolved != comp) {
            if (startWithReorder(resolved, app.pkg, 380)) return true
        }

        val target = resolved ?: comp
        val ok = run(
            "am start --user 0 -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -n $target -f 0x10200000"
        )
        Log.i(TAG, "LAUNCHER intent fallback ${app.pkg}: ok=$ok")
        return waitForeground(app.pkg, 900)
    }

    private fun startWithReorder(comp: String, pkg: String, waitMs: Long): Boolean {
        val out = exec("am start --user 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $comp --activity-reorder-to-front -f 0x10200000")
        val bad = out.contains("Error", true) ||
                out.contains("Unknown option", true) ||
                out.contains("Exception", true) ||
                out.contains("Warning", true) && !out.contains("Starting", true)
        if (!bad) {
            if (waitForeground(pkg, waitMs)) return true
            return false
        }
        Log.w(TAG, "reorder-to-front 被拒：${out.trim().replace('\n', '|')}")
        return false
    }

    private fun resolveLauncherComponent(context: Context, pkg: String): String? {
        try {
            context.packageManager.getLaunchIntentForPackage(pkg)
                ?.component?.flattenToShortString()
                ?.takeIf { it.startsWith("$pkg/") }
                ?.let { return it }
        } catch (t: Throwable) {
            Log.w(TAG, "getLaunchIntentForPackage failed: $pkg", t)
        }
        val out = exec("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg")
        for (line in out.lineSequence().toList().asReversed()) {
            val s = line.trim()
            val slash = s.indexOf('/')
            if (slash <= 0 || slash == s.length - 1) continue
            if (s.substring(0, slash) == pkg) return s
        }
        return null
    }

    /** 轮询前台包名，命中立即返回 */
    fun waitForeground(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val out = RootShell.execTimed(
                "dumpsys activity activities | grep -m1 -E \"topResumedActivity|mResumedActivity\"",
                600L
            )
            if (out != null && FG_PATTERN.find(out)?.groupValues?.get(1) == pkg) return true
            try {
                Thread.sleep(60)
            } catch (ignored: InterruptedException) {
                return false
            }
        }
        return false
    }
}
