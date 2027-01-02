package com.hyperdock.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log

/** Local-only 5+15 ranking; a recent task ID is never a foreground-use signal. */
object AppSorter {
    private const val TAG = "HyperDock"
    private const val PREFS = "hyperdock_sorter_prefs"
    private const val KEY_RING = "launch_ring_v1"
    private const val KEY_SEARCH = "search_success_v2"
    private const val KEY_ORDER = "habitual_order_v2"
    private const val RING_CAP = 1500
    private const val CACHE_TTL_MS = 5 * DockRankPolicy.MINUTE
    private const val RECENT_REFRESH_MS = 3_000L
    private data class LaunchData(
        val visits: List<DockRankPolicy.Visit>,
        val searches: List<DockRankPolicy.Visit>,
        val foregroundMs: Map<String, Long>,
        val captured: Long,
        val checked: Long
    )
    @Volatile private var cache: LaunchData? = null
    @Volatile private var lastHome = emptyList<String>()
    private val lock = Any()

    @JvmStatic
    fun recordLaunch(context: Context, pkg: String, fromSearch: Boolean = false) {
        if (pkg.isBlank()) return
        synchronized(lock) {
            try {
                val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                fun appended(key: String): String =
                    (parse(sp.getString(key, "").orEmpty(), now) + DockRankPolicy.Visit(pkg, now))
                        .takeLast(RING_CAP).joinToString(";") { "${it.pkg},${it.time}" }
                val edit = sp.edit().putString(KEY_RING, appended(KEY_RING))
                if (fromSearch) edit.putString(KEY_SEARCH, appended(KEY_SEARCH))
                edit.apply()
            } catch (t: Throwable) {
                Log.w(TAG, "recordLaunch failed: ${t.message}")
            }
            cache = null
        }
    }

    @JvmStatic fun invalidate() { cache = null }

    /** For tied text matches; exact match quality remains the primary key. */
    fun searchOrder(): List<String> = lastHome

    @JvmStatic
    fun sort(context: Context, apps: List<RootController.RecentApp>): List<RootController.RecentApp> {
        if (apps.isEmpty()) return apps
        synchronized(lock) {
            val ctx = context.applicationContext
            val now = System.currentTimeMillis()
            val data = getData(ctx, now)
            val byPkg = apps.distinctBy { it.pkg }.associateBy { it.pkg }
            val stats = DockRankPolicy.scores(now, data.visits, data.searches, data.foregroundMs)
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val oldRaw = sp.getString(KEY_ORDER, "").orEmpty()
            val previous = oldRaw.split(';').filter { it.isNotBlank() }
            val habitual = DockRankPolicy.habitualOrder(byPkg.keys.toList(), previous, stats)
            val raw = habitual.joinToString(";")
            if (raw != oldRaw && AppCatalog.isLoaded) sp.edit().putString(KEY_ORDER, raw).apply()
            val home = DockRankPolicy.homeOrder(habitual, stats)
            lastHome = home
            return home.mapNotNull { byPkg[it] }
        }
    }

    private fun parse(raw: String, now: Long): List<DockRankPolicy.Visit> =
        raw.split(';').mapNotNull { s ->
            val sep = s.lastIndexOf(',')
            if (sep <= 0) return@mapNotNull null
            val ts = s.substring(sep + 1).toLongOrNull() ?: return@mapNotNull null
            if (ts !in (now - 30 * DockRankPolicy.DAY)..now) return@mapNotNull null
            DockRankPolicy.Visit(s.substring(0, sep), ts)
        }

    private fun getData(ctx: Context, now: Long): LaunchData {
        val previous = cache?.takeIf { now - it.captured in 0..CACHE_TTL_MS }
        if (previous != null && now - previous.checked in 0..RECENT_REFRESH_MS) return previous
        val events = ArrayList<DockRankPolicy.Visit>(previous?.visits.orEmpty())
        val foreground = HashMap<String, Long>(previous?.foregroundMs.orEmpty())
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (hasUsageStatsPermission(ctx)) {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            try {
                val from = previous?.let { (it.checked - 5_000L).coerceAtLeast(now - 30 * DockRankPolicy.DAY) }
                    ?: (now - 30 * DockRankPolicy.DAY)
                val history = usm?.queryEvents(from, now)
                val ev = UsageEvents.Event()
                val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    UsageEvents.Event.ACTIVITY_RESUMED else UsageEvents.Event.MOVE_TO_FOREGROUND
                var prev = ""
                var prevTime = 0L
                while (history != null && history.hasNextEvent()) {
                    history.getNextEvent(ev)
                    if (ev.eventType != target) continue
                    val pkg = ev.packageName ?: continue
                    if (pkg == ctx.packageName || ev.timeStamp > now) continue
                    // Activity-to-activity transitions within one app are not distinct switches.
                    if (pkg != prev || ev.timeStamp - prevTime >= 5 * DockRankPolicy.MINUTE) {
                        events.add(DockRankPolicy.Visit(pkg, ev.timeStamp))
                        prev = pkg
                        prevTime = ev.timeStamp
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "queryEvents failed: ${t.message}")
            }
            if (previous == null) try {
                usm?.queryUsageStats(UsageStatsManager.INTERVAL_MONTHLY,
                    now - 30 * DockRankPolicy.DAY, now).orEmpty().forEach { st ->
                    foreground[st.packageName] = (foreground[st.packageName] ?: 0L) + st.totalTimeInForeground
                }
            } catch (t: Throwable) {
                Log.w(TAG, "queryUsageStats failed: ${t.message}")
            }
        }

        // Merge verified Dock launches with system events. Suppress cross-source duplicates
        // within 10 seconds rather than discarding all local history when any system event exists.
        val systemTimes = events.groupBy { it.pkg }.mapValues { (_, v) -> v.map { it.time }.sorted() }
        for (visit in parse(sp.getString(KEY_RING, "").orEmpty(), now)) {
            val times = systemTimes[visit.pkg].orEmpty()
            val index = times.binarySearch(visit.time)
            val ins = if (index >= 0) index else -index - 1
            val nearby = (ins < times.size && kotlin.math.abs(times[ins] - visit.time) <= 10_000L) ||
                (ins > 0 && kotlin.math.abs(times[ins - 1] - visit.time) <= 10_000L)
            if (!nearby) events.add(visit)
        }
        val data = LaunchData(events.distinct().filter { it.time in (now - 30 * DockRankPolicy.DAY)..now },
            parse(sp.getString(KEY_SEARCH, "").orEmpty(), now), foreground, previous?.captured ?: now, now)
        cache = data
        return data
    }

    private fun hasUsageStatsPermission(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        else appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) { false }
}
