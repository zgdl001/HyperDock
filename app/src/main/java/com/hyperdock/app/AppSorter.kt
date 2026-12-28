package com.hyperdock.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.pow

/**
 * HyperDock V2.3 自包含应用排序器（无需改动 AppCatalog / RootController）：
 *
 * 1) 顶部动态区（0–10 个，最多 2 行）：
 *    - 条件：过去 30 分钟内有启动事件 OR 当前在后台/最近任务中（taskId > 0）。
 *    - 排序：按最近打开时间倒序（无时间戳的存活任务排在有时间戳之后并保留原序），最多保留 10 个。
 *    - 零个符合时自动折叠为 0，常驻高频区直接从第 1 行开始。
 *
 * 2) 常驻高频区（其余全部应用）：
 *    - 严格去重：排除顶部动态区已出现的所有包名。
 *    - 算法：仅基于「启动事件」的 7 天半衰期 Frecency：
 *        score = Σ 0.5 ^ (ageHours / 168.0)
 *      叠加轻量 ±2 小时时段加权（× 1.3，跨午夜循环计算）。
 *    - 兜底：若未授予 PACKAGE_USAGE_STATS 或事件为空，自动合并应用内最近 500 次启动环形缓冲，
 *      同分保留 AppCatalog 原顺序。
 *
 * 3) 性能：无后台轮询；10 分钟轻量内存缓存，仅在呼出或显式记录新启动时更新。
 */
object AppSorter {

    private const val TAG = "HyperDock"
    private const val PREFS = "hyperdock_sorter_prefs"
    private const val KEY_RING = "launch_ring_v1"

    private const val MAX_DYNAMIC_APPS = 10
    private const val DYNAMIC_WINDOW_MS = 30L * 60L * 1000L          // 30 分钟
    private const val LOOKBACK_WINDOW_MS = 30L * 24L * 60L * 60L * 1000L // 30 天
    private const val HALF_LIFE_HOURS = 168.0                        // 7 天半衰期
    private const val TIME_OF_DAY_BOOST = 1.3
    private const val TIME_OF_DAY_WINDOW_HOURS = 2
    private const val RING_CAP = 500
    private const val CACHE_TTL_MS = 10L * 60L * 1000L               // 10 分钟缓存

    private class LaunchData(
        val lastLaunchMs: Map<String, Long>,
        val frecencyScore: Map<String, Double>,
        val capturedAtMs: Long
    )

    @Volatile
    private var cachedData: LaunchData? = null
    private val lock = Any()

    /** 在用户从 HyperDock 点击 / 拖拽小窗 / 分屏启动应用时记录一次启动事件 */
    @JvmStatic
    fun recordLaunch(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            try {
                val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val raw = sp.getString(KEY_RING, "") ?: ""
                val entries = ArrayList<String>(RING_CAP + 4)
                if (raw.isNotEmpty()) {
                    for (part in raw.split(';')) {
                        if (part.isNotEmpty()) entries.add(part)
                    }
                }
                entries.add("$pkg,$now")
                val start = (entries.size - RING_CAP).coerceAtLeast(0)
                val trimmed = if (start > 0) entries.subList(start, entries.size) else entries
                sp.edit().putString(KEY_RING, trimmed.joinToString(";")).apply()
            } catch (t: Throwable) {
                Log.w(TAG, "AppSorter.recordLaunch failed: ${t.message}")
            }
            // 失效缓存，保证下次呼出时立即把刚打开的应用置入顶部动态区
            cachedData = null
        }
    }

    /** 清空内存缓存（例如强制刷新列表时） */
    @JvmStatic
    fun invalidate() {
        cachedData = null
    }

    /**
     * 对 AppCatalog.orderedApps(...) 返回的列表执行 V2.3 排序。
     * 安全：即使未授权 UsageStats 或没有任何历史事件，也会无崩溃退化为「活跃任务置顶 + 原序」。
     */
    @JvmStatic
    fun sort(context: Context, apps: List<RootController.RecentApp>): List<RootController.RecentApp> {
        if (apps.size <= 1) return apps

        val now = System.currentTimeMillis()
        val data = getOrBuildLaunchData(context.applicationContext, now)

        // 记录原始索引，用于稳定兜底排序
        val origIndex = HashMap<String, Int>(apps.size * 2)
        val byPkg = LinkedHashMap<String, RootController.RecentApp>(apps.size * 2)
        apps.forEachIndexed { idx, app ->
            if (!byPkg.containsKey(app.pkg)) {
                byPkg[app.pkg] = app
                origIndex[app.pkg] = idx
            }
        }
        val uniqueApps = byPkg.values.toList()

        // 1) 顶部动态区：过去 30 分钟内启动 OR 当前在后台/最近任务中（taskId > 0）
        val dynamicCandidates = ArrayList<RootController.RecentApp>()
        for (app in uniqueApps) {
            val lastMs = data.lastLaunchMs[app.pkg] ?: 0L
            val launchedRecently = lastMs > 0L && (now - lastMs) in 0L..DYNAMIC_WINDOW_MS
            val isTaskActive = app.taskId > 0
            if (launchedRecently || isTaskActive) {
                dynamicCandidates.add(app)
            }
        }

        dynamicCandidates.sortWith(Comparator { a, b ->
            val ta = data.lastLaunchMs[a.pkg] ?: 0L
            val tb = data.lastLaunchMs[b.pkg] ?: 0L
            val cmp = tb.compareTo(ta)
            if (cmp != 0) cmp
            else (origIndex[a.pkg] ?: 0).compareTo(origIndex[b.pkg] ?: 0)
        })

        val dynamicZone = if (dynamicCandidates.size > MAX_DYNAMIC_APPS) {
            dynamicCandidates.subList(0, MAX_DYNAMIC_APPS)
        } else {
            dynamicCandidates
        }

        val dynamicSet = HashSet<String>(dynamicZone.size * 2)
        for (app in dynamicZone) {
            dynamicSet.add(app.pkg)
        }

        // 2) 常驻高频区：严格去重，按 7 天半衰期 Frecency（含 ±2h 时段加权）降序
        val frequentZone = ArrayList<RootController.RecentApp>(uniqueApps.size)
        for (app in uniqueApps) {
            if (!dynamicSet.contains(app.pkg)) {
                frequentZone.add(app)
            }
        }

        frequentZone.sortWith(Comparator { a, b ->
            val sa = data.frecencyScore[a.pkg] ?: 0.0
            val sb = data.frecencyScore[b.pkg] ?: 0.0
            val cmp = sb.compareTo(sa)
            if (cmp != 0) cmp
            else (origIndex[a.pkg] ?: 0).compareTo(origIndex[b.pkg] ?: 0)
        })

        val result = ArrayList<RootController.RecentApp>(dynamicZone.size + frequentZone.size)
        result.addAll(dynamicZone)
        result.addAll(frequentZone)
        return result
    }

    private fun getOrBuildLaunchData(appCtx: Context, now: Long): LaunchData {
        val snap = cachedData
        if (snap != null && (now - snap.capturedAtMs) in 0L..CACHE_TTL_MS) {
            return snap
        }
        synchronized(lock) {
            val snap2 = cachedData
            if (snap2 != null && (now - snap2.capturedAtMs) in 0L..CACHE_TTL_MS) {
                return snap2
            }
            val built = buildLaunchData(appCtx, now)
            cachedData = built
            return built
        }
    }

    private fun buildLaunchData(appCtx: Context, now: Long): LaunchData {
        val lastMs = HashMap<String, Long>(64)
        val scores = HashMap<String, Double>(64)

        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        val nowHour = cal.get(Calendar.HOUR_OF_DAY)

        val hasUsageStats = hasUsageStatsPermission(appCtx)
        var eventCount = 0

        if (hasUsageStats) {
            try {
                val usm = appCtx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                if (usm != null) {
                    val events = usm.queryEvents(now - LOOKBACK_WINDOW_MS, now)
                    val ev = UsageEvents.Event()
                    val targetType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        UsageEvents.Event.ACTIVITY_RESUMED
                    } else {
                        @Suppress("DEPRECATION")
                        UsageEvents.Event.MOVE_TO_FOREGROUND
                    }
                    while (events != null && events.hasNextEvent()) {
                        events.getNextEvent(ev)
                        if (ev.eventType != targetType) continue
                        val pkg = ev.packageName ?: continue
                        val ts = ev.timeStamp
                        if (ts <= 0L || ts > now) continue
                        accumulateEvent(pkg, ts, now, nowHour, cal, lastMs, scores)
                        eventCount++
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AppSorter.queryEvents failed: ${t.message}")
            }
        }

        // 合并应用内启动环形缓冲（当无 UsageStats 权限或刚发生点击时确保即时生效）
        try {
            val sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = sp.getString(KEY_RING, "") ?: ""
            if (raw.isNotEmpty()) {
                for (part in raw.split(';')) {
                    val sep = part.lastIndexOf(',')
                    if (sep <= 0 || sep >= part.length - 1) continue
                    val pkg = part.substring(0, sep)
                    val ts = part.substring(sep + 1).toLongOrNull() ?: continue
                    if (ts <= 0L || ts > now || (now - ts) > LOOKBACK_WINDOW_MS) continue
                    // 若已从 UsageStats 读取到大量事件，仅用环形缓冲补齐更近的 30 分钟时间戳，避免重复加权
                    val prev = lastMs[pkg] ?: 0L
                    if (eventCount == 0) {
                        accumulateEvent(pkg, ts, now, nowHour, cal, lastMs, scores)
                    } else if (ts > prev) {
                        lastMs[pkg] = ts
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AppSorter ring read failed: ${t.message}")
        }

        return LaunchData(lastMs, scores, now)
    }

    private fun accumulateEvent(
        pkg: String,
        ts: Long,
        now: Long,
        nowHour: Int,
        cal: Calendar,
        lastMs: HashMap<String, Long>,
        scores: HashMap<String, Double>
    ) {
        val prevLast = lastMs[pkg] ?: 0L
        if (ts > prevLast) lastMs[pkg] = ts

        val ageHours = (now - ts).toDouble() / 3_600_000.0
        if (ageHours < 0.0) return

        var weight = 0.5.pow(ageHours / HALF_LIFE_HOURS)

        // ±2 小时时段轻量加权（× 1.3，跨午夜循环计算）
        cal.timeInMillis = ts
        val evHour = cal.get(Calendar.HOUR_OF_DAY)
        val rawDiff = abs(nowHour - evHour)
        val hourDiff = minOf(rawDiff, 24 - rawDiff)
        if (hourDiff <= TIME_OF_DAY_WINDOW_HOURS) {
            weight *= TIME_OF_DAY_BOOST
        }

        scores[pkg] = (scores[pkg] ?: 0.0) + weight
    }

    private fun hasUsageStatsPermission(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }
}
