package com.hyperdock.app

fun main() {
    val now = 2_000_000_000_000L
    val minute = DockRankPolicy.MINUTE
    val day = DockRankPolicy.DAY
    val ids = (1..30).map { "app$it" }
    val habits = ids.mapIndexed { i, pkg -> pkg to DockRankPolicy.Stats(100.0-i, 0.0, 0) }.toMap()
    fun order(s: Map<String, DockRankPolicy.Stats>) = DockRankPolicy.homeOrder(ids, s)
    val protected = ids.take(15)
    val noRecent = order(habits)
    check(noRecent.subList(5,20) == protected)
    check(noRecent.size == 30 && noRecent.distinct().size == 30)
    val sixPopular = habits.toMutableMap()
    for (pkg in ids.take(6)) sixPopular[pkg] = DockRankPolicy.Stats(100.0, 10.0, now)
    check(order(sixPopular) == noRecent)
    val sixUncommon = habits.toMutableMap()
    for ((i,pkg) in ids.drop(20).take(6).withIndex())
        sixUncommon[pkg] = DockRankPolicy.Stats(1.0, 6.0-i, now-i)
    val home = order(sixUncommon)
    check(home.take(5) == ids.subList(20,25))
    check(home.subList(5,20) == protected)
    check(home.size == ids.size && home.toSet() == ids.toSet())
    val short = DockRankPolicy.homeOrder(ids.take(17), habits)
    check(short.size == 17 && short.toSet() == ids.take(17).toSet())
    check(DockRankPolicy.homeOrder(emptyList(), emptyMap()).isEmpty())
    val visits = listOf(
        DockRankPolicy.Visit("old", now - 2*60*minute),
        DockRankPolicy.Visit("fresh", now - minute),
        DockRankPolicy.Visit("repeat", now - 5*minute),
        DockRankPolicy.Visit("repeat", now - 3*minute),
        DockRankPolicy.Visit("repeat", now - minute),
        DockRankPolicy.Visit("ancient", now - 31*day)
    )
    val stats = DockRankPolicy.scores(now, visits, emptyList(), mapOf("task-only" to 1_000_000L))
    check(stats["old"]!!.dynamic == 0.0)
    check(stats["task-only"]!!.dynamic == 0.0)
    check(stats["fresh"]!!.dynamic > 0.0)
    check(stats["repeat"]!!.dynamic > stats["fresh"]!!.dynamic)
    check("ancient" !in stats)
    check(stats["repeat"]!!.habit < 1.4) // multiple switches don't inflate long-term count
    val feedback = DockRankPolicy.scores(now, visits,
        List(20) { DockRankPolicy.Visit("fresh", now - it*6*minute) }, emptyMap())
    check(feedback["fresh"]!!.habit > stats["fresh"]!!.habit)
    check(feedback["fresh"]!!.habit - stats["fresh"]!!.habit <= 3.001)
    val old = listOf("a","b","c")
    val small = mapOf("a" to DockRankPolicy.Stats(10.0,0.0,0),
        "b" to DockRankPolicy.Stats(11.0,0.0,0), "c" to DockRankPolicy.Stats(2.0,0.0,0))
    check(DockRankPolicy.habitualOrder(old.reversed(),old,small) == old)
    val large = small + ("c" to DockRankPolicy.Stats(30.0,0.0,0))
    check(DockRankPolicy.habitualOrder(old, old, large).first() == "c")
    check(DockRankPolicy.habitualOrder(listOf("a","d"),old,large).toSet() == setOf("a","d"))
    println("PASS: protected 15, 6 popular/6 uncommon, dedup, no recents, small catalog, stale foreground, repeated switches, bounded feedback, hysteresis, filters")
}
