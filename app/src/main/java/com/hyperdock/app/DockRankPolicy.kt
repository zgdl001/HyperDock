package com.hyperdock.app

import kotlin.math.ln
import kotlin.math.pow

/** Pure ranking policy. Android data collection and layout are kept outside this class. */
internal object DockRankPolicy {
    const val DYNAMIC_SLOTS = 5
    const val PROTECTED_SLOTS = 15
    const val MINUTE = 60_000L
    const val DAY = 24 * 60 * MINUTE
    data class Visit(val pkg: String, val time: Long)
    data class Stats(val habit: Double, val dynamic: Double, val last: Long)

    fun scores(
        now: Long,
        visits: List<Visit>,
        searches: List<Visit>,
        foregroundMs: Map<String, Long>
    ): Map<String, Stats> {
        val history = visits.filter { it.time in (now - 30 * DAY)..now }
            .groupBy { it.pkg }
        val searchMap = searches.filter { it.time in (now - 30 * DAY)..now }.groupBy { it.pkg }
        val result = HashMap<String, Stats>()
        for (pkg in history.keys + searchMap.keys + foregroundMs.keys) {
            val times = history[pkg].orEmpty().map { it.time }.distinct().sorted()
            var lastHabit = Long.MIN_VALUE / 2
            var lastDynamic = Long.MIN_VALUE / 2
            var habit = 0.0
            var recent = 0.0
            var repeats = 0
            for (ts in times) {
                val age = now - ts
                // One long-term use per 5 minutes; fast app hopping is useful for the
                // current task, but must not permanently promote a temporary tool.
                if (ts - lastHabit >= 5 * MINUTE) {
                    habit += 0.5.pow(age.toDouble() / (7 * DAY)) +
                        0.35 * 0.5.pow(age.toDouble() / (30 * DAY))
                    lastHabit = ts
                }
                if (age <= 45 * MINUTE && ts - lastDynamic >= 20_000L) {
                    recent += 0.5.pow(age.toDouble() / (8 * MINUTE))
                    repeats++
                    lastDynamic = ts
                }
            }
            // Aggregate foreground time helps when Android has purged old detailed events.
            // Log scaling prevents video/game duration from dominating launcher frequency.
            habit += 0.75 * ln(1.0 + (foregroundMs[pkg] ?: 0L).coerceAtLeast(0) / 600_000.0)
            var feedback = 0.0
            var lastSearch = Long.MIN_VALUE / 2
            for (v in searchMap[pkg].orEmpty().sortedBy { it.time }) {
                if (v.time - lastSearch >= 5 * MINUTE) {
                    feedback += 0.6 * 0.5.pow((now - v.time).toDouble() / (7 * DAY))
                    lastSearch = v.time
                }
            }
            habit += feedback.coerceAtMost(3.0)
            val last = times.lastOrNull() ?: 0L
            val age = now - last
            val eligible = last > 0 && (age <= 30 * MINUTE || (repeats >= 2 && age <= 45 * MINUTE))
            // Fresh one-off launches beat stale tasks; cap repeats to avoid one app monopolizing.
            val dynamic = if (eligible) 3.0 * 0.5.pow(age.toDouble() / (8 * MINUTE)) +
                recent.coerceAtMost(3.0) + 0.15 * ln(1.0 + habit) else 0.0
            result[pkg] = Stats(habit, dynamic, last)
        }
        return result
    }

    fun habitualOrder(packages: List<String>, previous: List<String>, stats: Map<String, Stats>): List<String> {
        val unique = packages.distinct()
        val avail = unique.toHashSet()
        val priorSet = previous.toHashSet()
        fun score(pkg: String) = stats[pkg]?.habit ?: 0.0
        val seed = if (previous.isEmpty())
            unique.sortedByDescending { score(it) }
        else previous.distinct().filter { it in avail } +
            unique.filterNot { it in priorSet }.sortedByDescending { score(it) }
        val order = seed.toMutableList()
        // Hysteresis: preserve established positions unless a challenger has a meaningful lead.
        for (i in 1 until order.size) {
            var j = i
            val challenger = order[j]
            while (j > 0) {
                val incumbent = order[j - 1]
                val old = score(incumbent)
                if (score(challenger) <= old * 1.18 + 0.5) break
                order[j] = incumbent
                j--
            }
            order[j] = challenger
        }
        return order
    }

    fun homeOrder(habitual: List<String>, stats: Map<String, Stats>): List<String> {
        val ordered = habitual.distinct()
        val protected = ordered.take(PROTECTED_SLOTS)
        val rest = ordered.drop(PROTECTED_SLOTS)
        val dynamic = rest.filter { (stats[it]?.dynamic ?: 0.0) > 0.0 }
            .sortedWith(compareByDescending<String> { stats[it]?.dynamic ?: 0.0 }
                .thenByDescending { stats[it]?.last ?: 0L }).take(DYNAMIC_SLOTS)
        // Fill unused first-row slots from the next habitual apps, not from the
        // protected 15. With >=20 installed apps, their positions never shift.
        val dynamicSet = dynamic.toHashSet()
        val first = dynamic + rest.filterNot { it in dynamicSet }
            .take(DYNAMIC_SLOTS - dynamic.size)
        val shown = (first + protected).toHashSet()
        return first + protected + rest.filterNot { it in shown }
    }
}
