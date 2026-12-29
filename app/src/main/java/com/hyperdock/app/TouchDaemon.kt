package com.hyperdock.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内置底角触发的 Java 侧桥接：以 root 启动原生守护进程 [hd_touchd]，通过 stdin/stdout
 * 收发协议。
 *
 * <p>轻量化与稳定性优化：
 * <ul>
 *   <li>launch / stop 中的 shell 与文件 IO 全部放到单线程后台执行器，绝不阻塞主线程（零 ANR）；</li>
 *   <li>按 APK {@code lastUpdateTime} 缓存 {@code hd_touchd} 二进制，未升级不重复写闪存；</li>
 *   <li>子进程 stderr 重定向到 {@code /dev/null}，防止长期运行管道写满阻塞。</li>
 * </ul>
 */
class TouchDaemon(private val context: Context) {

    interface Listener {
        fun onCornerSwipe(left: Boolean)
        fun onBlankTap()
    }

    companion object {
        private const val TAG = "HyperDock"
        private const val BIN_NAME = "hd_touchd"
        private const val STAMP_NAME = "hd_touchd.stamp"
    }

    @Volatile
    var listener: Listener? = null

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hd-touchd-ctrl").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private val starting = AtomicBoolean(false)

    /** 用户是否希望 daemon 存活。start() 置 true，stop() 置 false。 */
    private val wanted = AtomicBoolean(false)

    @Volatile
    private var proc: Process? = null
    @Volatile
    private var stdin: OutputStream? = null
    private var worker: Thread? = null

    /** 最近一次息屏/锁屏暂停状态：守护进程刚拉起 / 重启后据此立即同步下发 */
    @Volatile
    private var paused = false
    @Volatile
    private var cornerMask = 3

    /** 看门狗：daemon 意外退出后按退避重启，最多 6 次 */
    private var restarts = 0
    private val watchdog = object : Runnable {
        override fun run() {
            if (!wanted.get()) return
            if (restarts > 6) {
                Log.e(TAG, "hd_touchd giving up after $restarts restarts")
                return
            }
            restarts++
            Log.w(TAG, "hd_touchd watchdog restart #$restarts")
            io.execute {
                if (!wanted.get()) return@execute
                try {
                    launch()
                } catch (t: Throwable) {
                    Log.e(TAG, "watchdog relaunch failed: ${t.javaClass.simpleName}")
                }
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    /** 正在异步拉起（进程还没建好） */
    fun isStarting(): Boolean = starting.get()

    /** 最近一次成功启动使用的物理面板 max（诊断用） */
    @Volatile
    var absMaxX = 0
    @Volatile
    var absMaxY = 0

    /** 启动守护进程（异步执行 IO，不阻塞 UI 线程）。 */
    fun start() {
        wanted.set(true)
        if (running.get() || !starting.compareAndSet(false, true)) return
        restarts = 0
        io.execute {
            if (!wanted.get()) {
                starting.set(false)
                return@execute
            }
            try {
                launch()
            } catch (t: Throwable) {
                Log.e(TAG, "hd_touchd start failed: ${t.javaClass.simpleName}: ${t.message}")
                starting.set(false)
            }
        }
    }

    private fun launch() {
        val bin = ensureBinary()
        val (w, h, mx, my) = measure()
        if (!wanted.get()) {
            starting.set(false)
            return
        }

        // 先杀残留（上个进程若没被回收干净，grab 会一直占着）。
        // 强杀后等 200ms，让内核完成进程退出和 EVIOCGRAB 释放，避免新进程抢不到节点。
        try {
            RootShell.exec("pkill -9 -f $BIN_NAME; sleep 0.2")
        } catch (_: Throwable) {
        }
        // 等待 pkill 的 200ms 里可能已被 stop()：不要再拉起一个没人管的进程
        if (!wanted.get()) {
            starting.set(false)
            return
        }

        val cmd = "exec $bin $w $h $mx $my $cornerMask"
        Log.i(TAG, "hd_touchd launching: $cmd")
        val pb = ProcessBuilder("su", "-c", cmd)
        try {
            pb.redirectError(File("/dev/null"))
        } catch (_: Throwable) {
        }
        val p = pb.start()
        proc = p
        stdin = BufferedOutputStream(p.outputStream)
        writeLine("CORNERS $cornerMask\n")
        if (paused) writeLine("PAUSE 1\n")
        absMaxX = mx
        absMaxY = my
        running.set(true)
        starting.set(false)

        worker = Thread({ pump(p) }, "hd-touchd-pump").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        wanted.set(false)
        running.set(false)
        starting.set(false)
        ui.removeCallbacks(watchdog)
        restarts = 0
        // 立刻关 stdin 触发 EOF，daemon 毫秒级释放 grab
        val s = stdin
        stdin = null
        val p = proc
        proc = null
        io.execute {
            try {
                s?.close()
            } catch (_: Throwable) {
            }
            try {
                p?.destroy()
            } catch (_: Throwable) {
            }
            try {
                RootShell.exec("pkill -9 -f $BIN_NAME")
            } catch (_: Throwable) {
            }
        }
    }

    fun sendCornerMask(mask: Int) {
        cornerMask = mask and 3
        writeLine("CORNERS $cornerMask\n")
    }

    fun sendGuard(on: Boolean, l: Float, t: Float, r: Float, b: Float) {
        val line = if (on) {
            "GUARD ${l.toInt()} ${t.toInt()} ${r.toInt()} ${b.toInt()}\n"
        } else {
            "GUARD OFF\n"
        }
        writeLine(line)
    }

    /** 息屏/锁屏时暂停底角触发与 GUARD（触摸纯直通），亮屏解锁后恢复。 */
    fun sendPause(paused: Boolean) {
        this.paused = paused
        writeLine(if (paused) "PAUSE 1\n" else "PAUSE 0\n")
    }

    /** 与 sendGuard 同一套同步写入 stdin 逻辑；daemon 尚未拉起时仅记录暂停状态，待 launch() 补齐。 */
    @Synchronized
    private fun writeLine(line: String) {
        val s = stdin ?: return
        try {
            s.write(line.toByteArray())
            s.flush()
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun ensureBinary(): String {
        val dir = context.filesDir
        val f = File(dir, BIN_NAME)
        val stamp = File(dir, STAMP_NAME)
        val apkStamp = try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "${pi.lastUpdateTime}:${pi.longVersionCode}"
        } catch (_: Throwable) {
            ""
        }
        val needExtract = !f.exists() || f.length() == 0L ||
                apkStamp.isEmpty() ||
                (try { stamp.readText().trim() } catch (_: Throwable) { "" }) != apkStamp

        if (needExtract) {
            context.assets.open(BIN_NAME).use { ins ->
                f.outputStream().use { outs -> ins.copyTo(outs) }
            }
            try {
                if (apkStamp.isNotEmpty()) stamp.writeText(apkStamp)
            } catch (_: Throwable) {
            }
        }
        if (!f.canExecute()) {
            f.setExecutable(true, false)
        }
        return f.absolutePath
    }

    private fun measure(): IntArray {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var w = 1440
        var h = 3200
        try {
            val b = wm.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) {
                w = b.width()
                h = b.height()
            }
        } catch (_: Throwable) {
        }
        var mx = w * 10
        var my = h * 10
        try {
            val node = findNode()
            val dump = RootShell.execTimed("getevent -pl $node 2>&1", 4000L)
            if (!dump.isNullOrBlank()) {
                val rx = Regex("(?:ABS_MT_POSITION_X|0035)\\s*:\\s*value\\s*-?\\d+\\s*,\\s*min\\s*-?\\d+\\s*,\\s*max\\s*(\\d+)")
                val ry = Regex("(?:ABS_MT_POSITION_Y|0036)\\s*:\\s*value\\s*-?\\d+\\s*,\\s*min\\s*-?\\d+\\s*,\\s*max\\s*(\\d+)")
                rx.find(dump)?.groupValues?.get(1)?.toIntOrNull()?.let { mx = it }
                ry.find(dump)?.groupValues?.get(1)?.toIntOrNull()?.let { my = it }
            }
        } catch (_: Throwable) {
        }
        return intArrayOf(w, h, mx, my)
    }

    private fun findNode(): String {
        val dump = RootShell.execTimed("cat /proc/bus/input/devices", 4000L).orEmpty()
        val blocks = dump.split(Regex("\\r?\\n\\s*\\r?\\n"))
        var fallback: String? = null
        for (block in blocks) {
            if (block.contains("HyperDock")) continue
            var prop = 0
            var hasAbs = false
            var ev: String? = null
            for (raw in block.split("\n")) {
                val t = raw.trim()
                if (t.startsWith("H: Handlers=")) {
                    val m = Regex("event\\d+").find(t)
                    if (m != null) ev = "/dev/input/" + m.value
                } else if (t.startsWith("B: PROP=")) {
                    prop = t.substring(8).trim().substringBefore(' ').toIntOrNull(16) ?: 0
                } else if (t.startsWith("B: ABS=")) {
                    hasAbs = true
                }
            }
            if (ev == null) continue
            if ((prop and 0x2) != 0 && hasAbs) return ev
            if (fallback == null && hasAbs) fallback = ev
        }
        return fallback ?: "/dev/input/event7"
    }

    private fun pump(p: Process) {
        val ins = p.inputStream
        val reader = BufferedReader(InputStreamReader(ins), 256)
        try {
            var line: String?
            while (running.get()) {
                line = reader.readLine() ?: break
                if (line.isBlank()) continue
                dispatch(line.trim())
            }
        } catch (_: Throwable) {
        } finally {
            try {
                reader.close()
            } catch (_: Throwable) {
            }
            if (running.get()) {
                Log.w(TAG, "hd_touchd exited unexpectedly")
                running.set(false)
                ui.postDelayed(watchdog, 1_200L * (restarts + 1).coerceAtMost(6))
            }
        }
    }

    private fun dispatch(line: String) {
        Log.i(TAG, "hd_touchd: $line")
        when {
            line == "READY" -> {
                // 就绪，无需动作
            }
            line.startsWith("TRIGGER CORNER_L") -> {
                ui.post { listener?.onCornerSwipe(true) }
            }
            line.startsWith("TRIGGER CORNER_R") -> {
                ui.post { listener?.onCornerSwipe(false) }
            }
            line.startsWith("BLANK_TAP") -> {
                ui.post { listener?.onBlankTap() }
            }
        }
    }
}
