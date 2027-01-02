package com.hyperdock.app

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.icu.text.Transliterator
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * 全机可启动应用轻量索引 + UsageStatsManager 三级排序 + 零依赖拼音/T9 搜索 + 过滤管理（V1.6）。
 *
 * V1.6 增量改进：拼音 / 首字母 / T9 搜索自动容错空格（英文原名仍支持带空格精确匹配），
 * 防止在 4 行微信比例键盘上误触空格键导致搜不到中文应用。
 */
object AppCatalog {

    private const val TAG = "HyperDock"
    private const val REFRESH_MIN_INTERVAL_MS = 5 * 60 * 1000L
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    data class Entry(
        val pkg: String,
        val label: String,
        val component: ComponentName,
        val labelLower: String,
        val pinyinFull: String,
        val pinyinInitials: String,
        val t9Full: String,
        val t9Initials: String,
        val firstInstallTime: Long,
        val lastUpdateTime: Long
    )

    private data class UsageRank(
        val launchCounts: Map<String, Int>,
        val totalForeground: Map<String, Long>,
        val lastUsed: Map<String, Long>
    )

    @Volatile
    private var entries: List<Entry> = emptyList()

    @Volatile
    private var lastScanAt = 0L

    @Volatile
    private var triedRootUsageGrant = false

    @Volatile
    private var usageRank: UsageRank = UsageRank(emptyMap(), emptyMap(), emptyMap())

    @Volatile
    private var lastUsageAt = 0L

    val isLoaded: Boolean
        get() = entries.isNotEmpty()

    fun isStale(): Boolean =
        entries.isEmpty() || (System.currentTimeMillis() - lastScanAt) > REFRESH_MIN_INTERVAL_MS

    fun invalidateCache() {
        lastScanAt = 0L
        lastUsageAt = 0L
    }

    fun allLaunchableEntries(): List<Entry> = entries

    @Synchronized
    fun refreshIfNeeded(context: Context, force: Boolean = false) {
        AppFilterManager.init(context)
        val now = System.currentTimeMillis()
        if (!force && entries.isNotEmpty() && now - lastScanAt <= REFRESH_MIN_INTERVAL_MS) {
            if (now - lastUsageAt > REFRESH_MIN_INTERVAL_MS) {
                refreshUsageStats(context)
            }
            AppFilterManager.refreshSystemHiddenApps(context, false)
            return
        }
        try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }

            val trans = createHanTransliterator()
            val hanCache = HashMap<Int, String>(256)
            val seenPkg = HashSet<String>(resolved.size)
            val list = ArrayList<Entry>(resolved.size)
            val selfPkg = context.packageName

            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == selfPkg) continue
                if (ai.applicationInfo?.enabled == false) continue
                if (!seenPkg.add(pkg)) continue

                val comp = ComponentName(pkg, ai.name)
                val label = try {
                    ri.loadLabel(pm).toString().trim().ifEmpty { pkg }
                } catch (_: Throwable) {
                    pkg
                }
                val (firstInstall, lastUpdate) = try {
                    val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0)
                    }
                    pi.firstInstallTime to pi.lastUpdateTime
                } catch (_: Throwable) {
                    0L to 0L
                }

                val keys = buildSearchKeys(label, trans, hanCache)
                list.add(
                    Entry(
                        pkg = pkg,
                        label = label,
                        component = comp,
                        labelLower = label.lowercase(Locale.ROOT),
                        pinyinFull = keys.full,
                        pinyinInitials = keys.initials,
                        t9Full = toT9(keys.full),
                        t9Initials = toT9(keys.initials),
                        firstInstallTime = firstInstall,
                        lastUpdateTime = lastUpdate
                    )
                )
            }

            entries = list
            lastScanAt = now
            refreshUsageStats(context)
            AppFilterManager.refreshSystemHiddenApps(context, force)
            Log.i(TAG, "AppCatalog scanned: ${list.size} launchable apps")
        } catch (t: Throwable) {
            Log.e(TAG, "AppCatalog scan failed", t)
        }
    }

    private fun createHanTransliterator(): Transliterator? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            Transliterator.getInstance("Han-Latin; Latin-ASCII")
        } catch (_: Throwable) {
            try {
                Transliterator.getInstance("Han-Latin; NFD; [:Nonspacing Mark:] Remove; NFC")
            } catch (t: Throwable) {
                Log.w(TAG, "Transliterator unavailable: ${t.javaClass.simpleName}")
                null
            }
        }
    }

    private fun refreshUsageStats(context: Context) {
        val rank = queryUsage(context)
        if (rank.launchCounts.isEmpty() && rank.totalForeground.isEmpty() && !triedRootUsageGrant) {
            triedRootUsageGrant = true
            try {
                val ok = RootShell.run("cmd appops set ${context.packageName} GET_USAGE_STATS allow")
                Log.i(TAG, "AppCatalog root GET_USAGE_STATS grant -> $ok")
                if (ok) {
                    usageRank = queryUsage(context)
                    lastUsageAt = System.currentTimeMillis()
                    return
                }
            } catch (t: Throwable) {
                Log.w(TAG, "grant GET_USAGE_STATS failed: ${t.javaClass.simpleName}")
            }
        }
        usageRank = rank
        lastUsageAt = System.currentTimeMillis()
    }

    private fun queryUsage(context: Context): UsageRank {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return UsageRank(emptyMap(), emptyMap(), emptyMap())
        val now = System.currentTimeMillis()
        val counts = HashMap<String, Int>()
        val lastUsed = HashMap<String, Long>()
        val totalFg = HashMap<String, Long>()
        val selfPkg = context.packageName

        try {
            val events = usm.queryEvents(now - 7L * DAY_MS, now)
            if (events != null) {
                val ev = UsageEvents.Event()
                val resumeType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                var prevPkg: String? = null
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    if (ev.eventType != resumeType) continue
                    val pkg = ev.packageName ?: continue
                    if (pkg == selfPkg) continue
                    if (pkg != prevPkg) {
                        counts[pkg] = (counts[pkg] ?: 0) + 1
                        prevPkg = pkg
                    }
                    val prevTs = lastUsed[pkg] ?: 0L
                    if (ev.timeStamp > prevTs) lastUsed[pkg] = ev.timeStamp
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "queryEvents failed: ${t.javaClass.simpleName}")
        }

        try {
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_MONTHLY,
                now - 30L * DAY_MS,
                now
            ).orEmpty()
            for (st in stats) {
                val pkg = st.packageName ?: continue
                if (pkg == selfPkg) continue
                totalFg[pkg] = (totalFg[pkg] ?: 0L) + st.totalTimeInForeground
                val prevTs = lastUsed[pkg] ?: 0L
                if (st.lastTimeUsed > prevTs) lastUsed[pkg] = st.lastTimeUsed
            }
        } catch (t: Throwable) {
            Log.w(TAG, "queryUsageStats failed: ${t.javaClass.simpleName}")
        }

        return UsageRank(counts, totalFg, lastUsed)
    }

    fun orderedApps(recents: List<RootController.RecentApp>): List<RootController.RecentApp> {
        val snap = entries
        val rank = usageRank
        val out = ArrayList<RootController.RecentApp>(maxOf(recents.size, snap.size))
        val added = HashSet<String>()
        val taskMap = HashMap<String, Int>(recents.size)
        for (r in recents) {
            taskMap[r.pkg] = r.taskId
            if (AppFilterManager.isFiltered(r.pkg)) continue
            if (added.add(r.pkg)) {
                out.add(r)
            }
        }

        val rest = snap.filter { it.pkg !in added && !AppFilterManager.isFiltered(it.pkg) }
        val useEventCounts = rank.launchCounts.isNotEmpty()
        val frequent = rest.filter { e ->
            if (useEventCounts) (rank.launchCounts[e.pkg] ?: 0) > 0
            else (rank.totalForeground[e.pkg] ?: 0L) > 0L
        }.sortedWith { a, b ->
            if (useEventCounts) {
                val c = (rank.launchCounts[b.pkg] ?: 0).compareTo(rank.launchCounts[a.pkg] ?: 0)
                if (c != 0) return@sortedWith c
            }
            val fg = (rank.totalForeground[b.pkg] ?: 0L).compareTo(rank.totalForeground[a.pkg] ?: 0L)
            if (fg != 0) return@sortedWith fg
            (rank.lastUsed[b.pkg] ?: 0L).compareTo(rank.lastUsed[a.pkg] ?: 0L)
        }

        val remaining = rest.filter { e ->
            if (useEventCounts) (rank.launchCounts[e.pkg] ?: 0) <= 0
            else (rank.totalForeground[e.pkg] ?: 0L) <= 0L
        }.sortedWith { a, b ->
            val lu = (rank.lastUsed[b.pkg] ?: 0L).compareTo(rank.lastUsed[a.pkg] ?: 0L)
            if (lu != 0) return@sortedWith lu
            val upd = b.lastUpdateTime.compareTo(a.lastUpdateTime)
            if (upd != 0) return@sortedWith upd
            b.firstInstallTime.compareTo(a.firstInstallTime)
        }

        for (e in frequent) {
            if (added.add(e.pkg)) {
                out.add(RootController.RecentApp(e.pkg, e.label, e.component, null, taskMap[e.pkg] ?: -1))
            }
        }
        for (e in remaining) {
            if (added.add(e.pkg)) {
                out.add(RootController.RecentApp(e.pkg, e.label, e.component, null, taskMap[e.pkg] ?: -1))
            }
        }
        return out
    }

    fun search(
        query: String,
        t9Mode: Boolean,
        recents: List<RootController.RecentApp>
    ): List<RootController.RecentApp> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return recents.filter { !AppFilterManager.isFiltered(it.pkg) }
        val qCompact = q.replace(" ", "")
        if (qCompact.isEmpty()) return recents.filter { !AppFilterManager.isFiltered(it.pkg) }

        val ordered = orderedApps(recents)
        val snap = entries
        val byPkg = HashMap<String, Entry>(snap.size)
        for (e in snap) byPkg[e.pkg] = e

        val isDigitsOnly = qCompact.all { it in '0'..'9' }
        val scored = ArrayList<Pair<Int, RootController.RecentApp>>()

        for (app in ordered) {
            if (AppFilterManager.isFiltered(app.pkg)) continue
            val e = byPkg[app.pkg]
            val score = if (e != null) {
                matchScore(e, q, qCompact, t9Mode && isDigitsOnly)
            } else {
                val l = app.label.lowercase(Locale.ROOT)
                when {
                    l.startsWith(q) -> 0
                    l.contains(q) -> 3
                    else -> -1
                }
            }
            if (score >= 0) scored.add(score to app)
        }

        val order = AppSorter.searchOrder().withIndex().associate { it.value to it.index }
        scored.sortWith(compareBy<Pair<Int, RootController.RecentApp>> { it.first }
            .thenBy { order[it.second.pkg] ?: Int.MAX_VALUE })
        return scored.map { it.second }
    }

    private fun matchScore(e: Entry, q: String, qCompact: String, asT9: Boolean): Int {
        if (asT9) {
            return when {
                e.t9Initials.startsWith(qCompact) -> 0
                e.t9Full.startsWith(qCompact) -> 1
                e.t9Initials.contains(qCompact) -> 2
                e.t9Full.contains(qCompact) -> 3
                e.labelLower.contains(q) -> 4
                else -> -1
            }
        }
        return when {
            e.labelLower.startsWith(q) -> 0
            e.pinyinInitials.startsWith(qCompact) -> 1
            e.pinyinFull.startsWith(qCompact) -> 2
            e.labelLower.contains(q) -> 3
            e.pinyinInitials.contains(qCompact) -> 4
            e.pinyinFull.contains(qCompact) -> 5
            e.pkg.lowercase(Locale.ROOT).contains(qCompact) -> 6
            else -> -1
        }
    }

    private data class SearchKeys(val full: String, val initials: String)

    private fun buildSearchKeys(
        label: String,
        trans: Transliterator?,
        hanCache: MutableMap<Int, String>
    ): SearchKeys {
        val full = StringBuilder(label.length * 2)
        val init = StringBuilder(label.length)
        var i = 0
        while (i < label.length) {
            val cp = label.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                val syl = hanCache.getOrPut(cp) { transliterateHan(cp, trans) }
                if (syl.isNotEmpty()) {
                    full.append(syl)
                    init.append(syl[0])
                }
                i += charCount
            } else if (cp < 128 && cp.toChar().isLetterOrDigit()) {
                val start = i
                while (i < label.length) {
                    val c2 = label[i]
                    if (c2.code < 128 && c2.isLetterOrDigit()) i++ else break
                }
                val run = label.substring(start, i)
                val runLow = run.lowercase(Locale.ROOT)
                full.append(runLow)
                if (run.length <= 2) {
                    init.append(runLow)
                } else {
                    init.append(runLow[0])
                    for (j in 1 until run.length) {
                        val prev = run[j - 1]
                        val cur = run[j]
                        if (cur.isUpperCase() && !prev.isUpperCase()) {
                            init.append(cur.lowercaseChar())
                        }
                    }
                }
            } else {
                i += charCount
            }
        }
        return SearchKeys(full.toString(), init.toString())
    }

    private fun transliterateHan(cp: Int, trans: Transliterator?): String {
        if (trans == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        return try {
            val raw = trans.transliterate(String(Character.toChars(cp)))
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                val low = ch.lowercaseChar()
                if (low in 'a'..'z' || low in '0'..'9') sb.append(low)
            }
            sb.toString()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun toT9(s: String): String {
        if (s.isEmpty()) return ""
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val d = when (ch) {
                'a', 'b', 'c' -> '2'
                'd', 'e', 'f' -> '3'
                'g', 'h', 'i' -> '4'
                'j', 'k', 'l' -> '5'
                'm', 'n', 'o' -> '6'
                'p', 'q', 'r', 's' -> '7'
                't', 'u', 'v' -> '8'
                'w', 'x', 'y', 'z' -> '9'
                in '0'..'9' -> ch
                else -> continue
            }
            sb.append(d)
        }
        return sb.toString()
    }
}
