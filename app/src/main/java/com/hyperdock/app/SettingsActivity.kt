package com.hyperdock.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 设置页（不再作为桌面图标入口，桌面图标已让位给 [SummonActivity]）。
 *
 * <p>保留三项状态、四个授权/启动按钮、两颗自测按钮，外加「内置底角手势」开关。
 * 开关关闭时停止 hd_touchd 并释放 EVIOCGRAB，外部唤起（图标 / ACTION_SUMMON）不受影响。
 */
class SettingsActivity : Activity() {

    companion object {
        private const val REQ_NOTIF = 1001
        private const val TAG = "HyperDock"

        /** 开关持久化键 */
        const val PREFS = "hyperdock_prefs"
        const val KEY_TOUCH_DAEMON = "touch_daemon_enabled"

        @JvmStatic
        fun touchDaemonEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_TOUCH_DAEMON, true)
    }

    private lateinit var tvRoot: TextView
    private lateinit var tvOverlay: TextView
    private lateinit var tvService: TextView
    private lateinit var tvA11y: TextView
    private lateinit var tvResult: TextView
    private lateinit var btnStart: Button
    private lateinit var swTouch: Switch

    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvRoot = findViewById(R.id.tvRootStatus)
        tvOverlay = findViewById(R.id.tvOverlayStatus)
        tvService = findViewById(R.id.tvServiceStatus)
        tvA11y = findViewById(R.id.tvA11yStatus)
        tvResult = findViewById(R.id.tvTestResult)
        btnStart = findViewById(R.id.btnStart)
        swTouch = findViewById(R.id.swTouchDaemon)

        findViewById<Button>(R.id.btnRoot).setOnClickListener { requestRoot() }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener { requestOverlay() }
        findViewById<Button>(R.id.btnA11y).setOnClickListener { enableA11y() }
        btnStart.setOnClickListener { toggleService() }
        findViewById<Button>(R.id.btnStop).setOnClickListener { stopService() }
        findViewById<Button>(R.id.btnTestA).setOnClickListener { testMiniWindow() }
        findViewById<Button>(R.id.btnTestB).setOnClickListener { testSplit() }
        findViewById<Button>(R.id.btnShowDock).setOnClickListener { showDockManually() }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { requestIgnoreBattery() }

        // 内置底角手势开关：读取持久化状态，切换时同步给 Service
        val enabled = touchDaemonEnabled(this)
        swTouch.isChecked = enabled
        DockOverlayService.touchDaemonEnabled = enabled
        swTouch.setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
            getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit().putBoolean(KEY_TOUCH_DAEMON, checked).apply()
            DockOverlayService.touchDaemonEnabled = checked
            val svc = DockOverlayService.current()
            if (svc != null) {
                svc.applyTouchDaemonEnabled(checked)
                toast(if (checked) "内置底角手势已启用" else "内置底角手势已关闭，grab 已释放")
            } else if (checked) {
                toast("将在悬浮层启动时启用内置底角手势")
            } else {
                toast("内置底角手势已关闭")
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ------------------------------------------------------------ 状态

    private fun refresh() {
        tvRoot.text = "Root：检测中…"
        tvRoot.setTextColor(getColor(R.color.text_secondary))

        val overlayOk = Settings.canDrawOverlays(this)
        tvOverlay.text = if (overlayOk) "悬浮窗权限：已授予" else "悬浮窗权限：未授予"
        tvOverlay.setTextColor(getColor(if (overlayOk) R.color.ok else R.color.warn))

        // 无障碍宿主是 HyperOS 上悬浮层能不能"看得见、摸得到"的前提，
        // 状态必须独立显示，不能和悬浮窗权限混在一起（两者互不替代）。
        val a11yOn = DockAccessibilityService.isConnected()
        val a11ySet = DockAccessibilityService.isEnabledInSettings(this)
        tvA11y.text = when {
            a11yOn -> "窗口宿主：已连接（TYPE_ACCESSIBILITY_OVERLAY）"
            a11ySet -> "窗口宿主：已勾选但未连接，系统正在拉起…"
            else -> "窗口宿主：未开启（缺它 HyperOS 会封杀悬浮层）"
        }
        tvA11y.setTextColor(getColor(if (a11yOn) R.color.ok else R.color.warn))

        val running = DockOverlayService.isRunning()
        val daemonOn = if (running) DockOverlayService.touchDaemonEnabled else touchDaemonEnabled(this)
        tvService.text = when {
            running && daemonOn -> "悬浮层：运行中（内置底角手势 · grab+uinput）"
            running -> "悬浮层：运行中（轻量 · 外部手势唤起）"
            else -> "悬浮层：未启动"
        }
        tvService.setTextColor(getColor(if (running) R.color.ok else R.color.warn))
        btnStart.text = if (running) "4 · 重启悬浮层" else "4 · 启动悬浮层"

        Thread({
            val root = RootShell.hasRoot()
            val daemon = RootShell.isDaemonAlive()
            val cached = RootController.cacheAgeMs()
            ui.post {
                tvRoot.text = if (root) {
                    "Root：已授予（uid=0）· su 常驻：${if (daemon) "已连接" else "降级 fork"}"
                } else {
                    "Root：未授予"
                }
                tvRoot.setTextColor(getColor(if (root) R.color.ok else R.color.warn))
                if (cached < Long.MAX_VALUE) {
                    tvService.text = tvService.text.toString().substringBefore(" · 缓存") +
                            " · 缓存 ${cached / 1000}s"
                }
            }
        }, "hyperdock-status").start()
    }

    // ------------------------------------------------------------ 授权 / 服务

    private fun requestRoot() {
        toast("正在唤起 Root 授权弹窗，请在 Magisk 里允许")
        Thread({
            val ok = RootShell.requestRoot()
            ui.post {
                toast(if (ok) "Root 授权成功" else "Root 授权失败或被拒绝")
                refresh()
            }
        }, "hyperdock-rootreq").start()
    }

    private fun requestOverlay() {
        if (Settings.canDrawOverlays(this)) {
            toast("悬浮窗权限已授予")
            return
        }
        toast("请在下一屏打开「显示在其他应用上层」")
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    /**
     * 用 Root 直接把本服务写进 secure settings，省掉让用户去设置里翻三层菜单。
     *
     * <p>写的是标准 AOSP 键：{@code enabled_accessibility_services}（冒号分隔的组件全名）
     * 和 {@code accessibility_enabled}。写完系统会通过 ContentObserver 自己拉起服务，
     * 通常 1~3 秒内 [DockAccessibilityService.onServiceConnected] 就会被调用。
     *
     * <p>写完必须**回读** secure settings 验证：MIUI 的权限管理有可能静默拒写，
     * 那就退回手动路径，绝不能让用户以为已经开好了。
     */
    private fun enableA11y() {
        if (DockAccessibilityService.isConnected()) {
            toast("无障碍服务已连接，无需重复开启")
            return
        }
        toast("正在通过 Root 写入无障碍配置…")
        Thread({
            val cn = DockAccessibilityService.component(this).flattenToString()
            val raw = RootShell.exec("settings get secure enabled_accessibility_services").trim()
            val cur = if (raw == "null") "" else raw
            val already = cur.split(':').any { it.trim().equals(cn, true) }
            val next = when {
                already -> cur
                cur.isBlank() -> cn
                else -> "$cur:$cn"
            }
            val w1 = RootShell.run("settings put secure enabled_accessibility_services $next")
            val w2 = RootShell.run("settings put secure accessibility_enabled 1")
            // 回读：以系统里真实落盘的内容为准，不信命令返回值
            val landed = try {
                android.provider.Settings.Secure.getString(
                    contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty().contains(cn)
            } catch (t: Throwable) {
                false
            }
            Log.i(TAG, "a11y write cur='$cur' next='$next' w=$w1/$w2 landed=$landed")
            ui.post {
                if (landed) {
                    toast("已写入，正在等待系统拉起无障碍服务…")
                    for (d in longArrayOf(1_500L, 3_500L, 6_000L, 9_000L)) {
                        ui.postDelayed({ refresh() }, d)
                    }
                } else {
                    toast("写入被系统拒绝，请在打开的设置页里手动勾选「${getString(R.string.a11y_label)}」")
                    openA11ySettings()
                }
            }
        }, "hyperdock-a11y").start()
    }

    private fun openA11ySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (t: Throwable) {
            toast("无法打开无障碍设置：${t.javaClass.simpleName}")
        }
    }

    private fun toggleService() {
        // 无障碍没连上时不阻止启动（窗口会降级成 2038），但必须明确告诉用户"现在多半看不见"
        if (!DockAccessibilityService.isConnected()) {
            toast("提示：无障碍未连接，HyperOS 可能把悬浮层整屏封杀")
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("先点 2，授予悬浮窗权限")
            requestOverlay()
            return
        }
        val svc = Intent(this, DockOverlayService::class.java)
        if (DockOverlayService.isRunning()) {
            stopService(svc)
            toast("正在重启悬浮层…")
        }
        startForegroundService(svc)
        ui.postDelayed({ refresh() }, 700)
        toast("已启动：可用 EdgeX / 桌面图标召唤 Dock")
    }

    private fun stopService() {
        stopService(Intent(this, DockOverlayService::class.java))
        ui.postDelayed({ refresh() }, 400)
        toast("悬浮层已停止")
    }

    /** 快捷申请忽略电池优化（保持轻量前台服务后台常驻） */
    private fun requestIgnoreBattery() {
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("已忽略电池优化")
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Throwable) {
                toast("无法打开电池优化设置：${e.javaClass.simpleName}")
            }
        }
    }

    /** 不经过角落手势，直接让 Dock 弹出来（隔离排查用） */
    private fun showDockManually() {
        if (!DockOverlayService.isRunning()) {
            toast("先点 3 启动悬浮层")
            return
        }
        startService(
            Intent(this, DockOverlayService::class.java)
                .setAction(DockOverlayService.ACTION_SHOW_DOCK)
        )
        toast("已要求 Dock 弹出，请回桌面查看")
        ui.postDelayed({ moveTaskToBack(true) }, 500)
    }

    // ------------------------------------------------------------ 自测

    private fun testMiniWindow() {
        appendResult("=== 小窗通道自测 ===")
        Thread({
            val app = firstRecent()
            if (app == null) {
                ui.post { appendResult("没有可用的最近任务（先开几个 App 再试）") }
                return@Thread
            }
            appendResult("目标：${app.label}（${app.pkg}）taskId=${app.taskId}")
            val t0 = System.currentTimeMillis()
            val ok = try {
                MiniWindow.open(app.taskId, MiniWindow.CORNER_LEFT_TOP)
            } catch (t: Throwable) {
                appendResult("异常：$t")
                false
            }
            val ms = System.currentTimeMillis() - t0
            appendResult("结果：${if (ok) "成功进小窗" else "失败"}（${ms}ms）")
            appendResult("当前 freeform 任务：${MiniWindow.freeformTaskIds()}")
        }, "hyperdock-test-mini").start()
    }

    private fun testSplit() {
        appendResult("=== 分屏通道自测 ===")
        Thread({
            val app = firstRecent()
            if (app == null) {
                ui.post { appendResult("没有可用的最近任务") }
                return@Thread
            }
            appendResult("目标：${app.label}（${app.pkg}）")
            val t0 = System.currentTimeMillis()
            val ok = try {
                SplitWindow.start(this, app.pkg)
            } catch (t: Throwable) {
                appendResult("异常：$t")
                false
            }
            val ms = System.currentTimeMillis() - t0
            appendResult("结果：${if (ok) "已进入系统分屏" else "未进入分屏"}（${ms}ms）")
            appendResult(SplitWindow.splitSnapshot())
        }, "hyperdock-test-split").start()
    }

    private fun firstRecent(): RootController.RecentApp? =
        try {
            RootController.refresh(this, 3).firstOrNull()
        } catch (t: Throwable) {
            Log.e(TAG, "firstRecent failed", t)
            null
        }

    private fun appendResult(text: String) {
        // 自测跑在后台线程，任何 View 操作必须切回主线程
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post { appendResult(text) }
            return
        }
        val cur = tvResult.text?.toString().orEmpty()
        val base = if (cur.isBlank() || cur.startsWith("自测结果")) "" else cur
        val next = if (base.isEmpty()) text else "$base\n$text"
        tvResult.text = if (next.length > 4000) next.takeLast(4000) else next
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
