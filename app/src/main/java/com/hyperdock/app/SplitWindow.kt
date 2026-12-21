package com.hyperdock.app

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 系统原生上下分屏（HyperOS 4 自己的分屏 UI：中间有可拖动的分隔条，不是自绘的假分屏）。
 *
 * <p>入口是 {@code ActivityManager.startIntentInSplitScreen(PendingIntent, int userId)}。
 * 在 API 37 上它的 hiddenapi 标记是 `0x0020 (SDK,TEST-API)` —— 不是 BLOCKED，
 * 反射可见、可以直接 invoke（V0.9 探针实测：`mInSplitScreen=true`、
 * `mBounds=Rect(0,1612-1440,3200)`、`mWindowingMode=multi-window`）。
 *
 * <p>两个踩过的坑：
 * <ul>
 *   <li>它是**实例方法**，必须 `getSystemService(ACTIVITY_SERVICE)` 拿实例再 invoke，
 *       用 static invoke 会抛"非静态方法"；</li>
 *   <li>系统把 PendingIntent 里新起的 Activity 放一侧、当前应用留另一侧，
 *       所以"目标进上半屏 / 当前进下半屏"由调用顺序决定，不能靠参数指定。</li>
 * </ul>
 */
object SplitWindow {

    private const val TAG = "HyperDock"

    private data class Impl(val method: java.lang.reflect.Method?, val argCount: Int)

    private var cached: Impl? = null

    /** 枚举 ActivityManager 上所有 startIntentInSplitScreen 重载签名（真机探测，只读） */
    fun probe(): String {
        val lines = try {
            ActivityManager::class.java.declaredMethods
                .filter { it.name == "startIntentInSplitScreen" }
                .map { m ->
                    "startIntentInSplitScreen(${m.parameterTypes.joinToString(", ") { it.name }}) mod=0x${Integer.toHexString(m.modifiers)}"
                }
        } catch (t: Throwable) {
            listOf("probe failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        Log.i(TAG, "startIntentInSplitScreen overloads（${lines.size}）:\n" + lines.joinToString("\n"))
        return lines.joinToString("\n")
    }

    /** 找到可用的 startIntentInSplitScreen 重载（2 参优先） */
    private fun resolve(): Impl? {
        cached?.let { return it }
        probe()
        val cls = ActivityManager::class.java
        var found: Impl? = null
        for (m in cls.declaredMethods) {
            if (m.name != "startIntentInSplitScreen") continue
            val p = m.parameterTypes
            if (p.size == 2 && p[0] == PendingIntent::class.java && p[1] == Int::class.javaPrimitiveType) {
                found = Impl(m, 2)
                break
            }
            if (found == null && p.size == 3) {
                found = Impl(m, 3)
            }
        }
        if (found != null) {
            try {
                found.method!!.isAccessible = true
            } catch (t: Throwable) {
                Log.w(TAG, "setAccessible failed: ${t.javaClass.simpleName}")
            }
            Log.i(TAG, "startIntentInSplitScreen 命中：${found.method} args=${found.argCount}")
        } else {
            Log.e(TAG, "startIntentInSplitScreen 未找到（API 可能又变了）")
        }
        cached = found
        return found
    }

    /**
     * 把 pkg 放进分屏的一侧。
     * @return 是否确认进入了 split
     */
    fun start(context: Context, pkg: String): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am == null) {
            Log.e(TAG, "ActivityManager 不可用")
            return false
        }
        val impl = resolve() ?: return false

        val launch = try {
            context.packageManager.getLaunchIntentForPackage(pkg)
        } catch (t: Throwable) {
            null
        }
        if (launch == null) {
            Log.w(TAG, "getLaunchIntentForPackage($pkg) = null")
            return false
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // 每次带上 source bounds，系统靠它决定放哪一侧（无 bounds 时默认另一侧）
        val pi = PendingIntent.getActivity(
            context,
            pkg.hashCode() and 0xFFFF,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return try {
            when (impl.argCount) {
                2 -> impl.method!!.invoke(am, pi, 0)
                else -> impl.method!!.invoke(am, pi, 0, 0)
            }
            Log.i(TAG, "startIntentInSplitScreen($pkg) 已下发（args=${impl.argCount}）")
            waitSplit(1200)
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            Log.e(TAG, "startIntentInSplitScreen($pkg) 抛异常：$cause")
            false
        }
    }

    /** 退出分屏（退出后两侧合并回单任务） */
    fun exit(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return try {
            val m = ActivityManager::class.java.declaredMethods.firstOrNull {
                it.name == "exitSplitScreen" && it.parameterTypes.size == 1
            } ?: return false
            m.isAccessible = true
            m.invoke(am, 0)
            Log.i(TAG, "exitSplitScreen 已下发")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "exitSplitScreen 失败：$t")
            false
        }
    }

    /** 当前是否处于分屏（读 dumpsys，root 通道） */
    fun isInSplit(): Boolean {
        val out = RootShell.execTimed(
            "dumpsys activity activities | grep -c 'mInSplitScreen=true'",
            1200L
        ) ?: return false
        return (out.trim().lineSequence().lastOrNull()?.toIntOrNull() ?: 0) > 0
    }

    /** 分屏两侧的任务描述，用于日志断言（每行截断，避免整段 dumpsys 刷爆 logcat 环形缓冲） */
    fun splitSnapshot(): String =
        RootShell.execTimed(
            "dumpsys activity activities | grep -E 'mInSplitScreen=true|mWindowingMode=|mBounds=Rect' | head -n 8",
            1400L
        )?.lineSequence()
            ?.map { if (it.length > 110) it.take(110) + "…" else it }
            ?.joinToString("\n")
            ?.trim()
            .orEmpty()

    private fun waitSplit(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var hits = 0
        while (System.currentTimeMillis() < deadline) {
            // 单次采样会撞上过渡态，要求连续两次都读到才算真分屏
            if (isInSplit()) {
                hits++
                if (hits >= 2) return true
            } else {
                hits = 0
            }
            Thread.sleep(140)
        }
        return false
    }
}
