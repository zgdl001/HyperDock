package com.hyperdock.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import android.view.animation.PathInterpolator
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 悬浮层主服务（V2.0 · 全屏铺底 + 小白条安全区 + 实时 RenderNode blur/sat/AGSL 液态玻璃浮标 + 图标位图缓存）。
 *
 * 生命周期状态机：HIDDEN → SHOWN → DRAGGING → HIDDEN；
 * 彻底移除 FLAG_BLUR_BEHIND 全屏虚化，所有模糊严格收敛于卡片与独立按钮圆角内部；
 * 所有悬浮窗仅在 SHOWN / DRAGGING 期间按需挂载，收起后全部 removeViewImmediate，空闲窗口数为 0。
 */
class DockOverlayService : Service(),
    MainDockPanelView.Listener,
    SearchPanelView.Listener {

    companion object {
        const val TAG = "HyperDock"
        private const val CHANNEL_ID = "hyperdock_dock"
        private const val NOTIF_ID = 4721

        /** 调试入口：不经过热区直接呼出 Dock */
        const val ACTION_SHOW_DOCK = "com.hyperdock.action.SHOW_DOCK"

        /** 外部唤起（点击图标 / EdgeX 等第三方手势软件）：未显示则弹出，已显示则收起 */
        const val ACTION_TOGGLE_DOCK = "com.hyperdock.action.TOGGLE_DOCK"

        /** 无操作自动收起时长（60 秒，任意交互自动重置，拖拽期间暂停） */
        private const val AUTO_HIDE_MS = 60_000L

        /** 缓存超过这个年龄，呼出时立刻补刷新 */
        private const val STALE_MS = 2_500L

        /** 贴底全宽半屏抽屉底边留白（0 = 齐平贴底） */
        private const val MAIN_PANEL_Y_DP = 0

        /** 搜索面板未测量前的预期高度 */
        private const val SEARCH_PANEL_H_DP = 453

        /** 后台静默预热的图标数量 */
        private const val ICON_PREWARM_COUNT = 35

        /** 启动后延迟预热图标的毫秒数 */
        private const val ICON_PREWARM_DELAY_MS = 1_500L

        /** "桌面"的判定集合（仅用于分屏前置校验：桌面不参与分屏） */
        private val HOME_PKGS = setOf("com.miui.home", "com.miui.personalassistant")

        private fun isHome(pkg: String?): Boolean =
            pkg != null && (pkg in HOME_PKGS || pkg.startsWith("com.miui.home."))

        @Volatile
        private var runningFlag = false

        @Volatile
        private var hostListener: DockOverlayService? = null

        @Volatile
        var touchDaemonEnabled = true

        @JvmStatic
        fun isRunning(): Boolean = runningFlag

        @JvmStatic
        fun current(): DockOverlayService? = hostListener

        @JvmStatic
        fun onOverlayHostChanged() {
            val svc = hostListener ?: return
            svc.ui.post { svc.rebuildWindows() }
        }

        @JvmStatic
        fun onForegroundAppChanged(pkg: String) {
            val svc = hostListener ?: return
            svc.ui.post { svc.schedulePreRefresh(pkg) }
        }

        @JvmStatic
        fun onFilterChanged() {
            val svc = hostListener ?: return
            svc.ui.post { svc.handleFilterChanged() }
        }
    }

    private enum class State { HIDDEN, SHOWN, DRAGGING }

    private enum class Mode { MAIN, SEARCH }

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var io: ExecutorService? = null

    private var activeWm: WindowManager? = null
    private fun win(): WindowManager = activeWm ?: wm

    private var touchDaemon: TouchDaemon? = null

    private var mainPanel: MainDockPanelView? = null
    private var homeSnapshot: List<RootController.RecentApp>? = null
    private var mainPanelLp: WindowManager.LayoutParams? = null
    private var mainPanelAttached = false
    private var quickStrip: QuickActionStrip? = null
    private var quickStripLp: WindowManager.LayoutParams? = null
    private var quickStripY = -1

    private var searchPanel: SearchPanelView? = null
    private var searchLp: WindowManager.LayoutParams? = null
    private var searchAttached = false

    private var preview: DragPreviewView? = null
    private var backdrop: View? = null

    @Volatile
    private var state = State.HIDDEN

    private var panelMode = Mode.MAIN
    private var currentPalette: DockTheme.Palette = DockTheme.DARK
    private var hostReady = false
    private var showUseGuard = false
    private var windowOnScreen = false
    private var draggedApp: RootController.RecentApp? = null

    private val refreshing = AtomicBoolean(false)
    private var summonSeq = 0
    private var lastAutoIsDark: Boolean? = null
    private var animator: ValueAnimator? = null
    private val guardRect = Rect()
    private val tmpLoc = IntArray(2)
    private val enterInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private var screenReceiver: BroadcastReceiver? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate() {
        super.onCreate()
        AppFilterManager.init(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        io = Executors.newSingleThreadExecutor { r -> Thread(r, "hyperdock-io") }
        touchDaemonEnabled = SettingsActivity.touchDaemonEnabled(this)

        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            val rec = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            Log.i(TAG, "screen off: hideDock + pause hd_touchd")
                            hideDock()
                            touchDaemon?.sendPause(true)
                        }
                        Intent.ACTION_USER_PRESENT -> {
                            Log.i(TAG, "user present: resume hd_touchd")
                            touchDaemon?.sendPause(false)
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            if (!isLockedOrScreenOff()) {
                                Log.i(TAG, "screen on (no keyguard): resume hd_touchd")
                                touchDaemon?.sendPause(false)
                            }
                        }
                    }
                }
            }
            screenReceiver = rec
            registerReceiver(rec, filter)
        } catch (t: Throwable) {
            Log.w(TAG, "register screen receiver failed: ${t.javaClass.simpleName}")
        }

        io?.execute { warmUp() }
        ui.postDelayed({
            val exec = io ?: return@postDelayed
            exec.execute {
                try {
                    AppCatalog.refreshIfNeeded(this)
                    refreshQuickActions()
                    val pkgs = AppCatalog.orderedApps(RootController.cached()).map { it.pkg }
                    IconBitmapCache.clearMissing()
                    IconBitmapCache.prewarm(this, pkgs, ICON_PREWARM_COUNT)
                    Log.i(TAG, "icon prewarm queued: ${pkgs.size.coerceAtMost(ICON_PREWARM_COUNT)}")
                } catch (t: Throwable) {
                    Log.w(TAG, "icon prewarm failed: ${t.javaClass.simpleName}")
                }
            }
        }, ICON_PREWARM_DELAY_MS)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        runningFlag = true
        hostListener = this
        if (!hostReady) ui.post { attachAll() }
        when (intent?.action) {
            ACTION_SHOW_DOCK -> {
                Log.i(TAG, "manual show via intent")
                ui.postDelayed({
                    if (isLockedOrScreenOff()) {
                        Log.i(TAG, "show intent ignored: locked or screen off")
                        hideDock()
                    } else {
                        showDock()
                    }
                }, 400)
            }
            ACTION_TOGGLE_DOCK -> {
                Log.i(TAG, "toggle via intent (external summon)")
                ui.post {
                    if (isLockedOrScreenOff()) {
                        Log.i(TAG, "toggle intent ignored: locked or screen off")
                        hideDock()
                        return@post
                    }
                    when (state) {
                        State.SHOWN -> hideDock()
                        State.HIDDEN -> showDock()
                        State.DRAGGING -> Log.i(TAG, "toggle ignored while dragging")
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runningFlag = false
        hostListener = null
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        screenReceiver = null
        ui.removeCallbacksAndMessages(null)
        detachAll()
        LiquidGlassEngine.releaseBackdrop()
        val d = touchDaemon
        touchDaemon = null
        d?.stop()
        io?.shutdownNow()
        io = null
        RootShell.shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (state != State.HIDDEN) hideDock()
        val p = DockTheme.resolve(this, newConfig)
        currentPalette = p
        mainPanel?.palette = p
        searchPanel?.palette = p
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        IconBitmapCache.onTrimMemory()
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            RootController.trimMemory()
        }
    }

    private fun warmUp() {
        try {
            val t0 = System.currentTimeMillis()
            val list = RootController.refresh(this, 60)
            Log.i(TAG, "warmUp ok: ${list.size} apps in ${System.currentTimeMillis() - t0}ms")
            try {
                SplitWindow.probe()
            } catch (_: Throwable) {
            }
            try {
                AppCatalog.refreshIfNeeded(this)
                refreshQuickActions()
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            Log.e(TAG, "warmUp failed", t)
        }
    }

    // ---------------------------------------------------------------- 通知

    private fun goForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "HyperDock 悬浮层", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
        )

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("HyperDock 运行中")
            .setContentText("轻量常驻 · 底角手势 / 外部手势唤起 Dock")
            .setSmallIcon(R.drawable.ic_stat_dock)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()

        startForeground(NOTIF_ID, n)
    }

    // ---------------------------------------------------------------- 挂载与卸载

    private fun attachAll() {
        activeWm = DockAccessibilityService.overlayWindowManager() ?: wm
        hostReady = true
        Log.i(TAG, "attachAll with wm=${if (activeWm === wm) "app" else "a11y-overlay"}")
        startTouchDaemon()
    }

    private fun rebuildWindows() {
        val a11y = DockAccessibilityService.isConnected()
        Log.i(TAG, "rebuild windows (a11y=$a11y, type=${if (a11y) "2032" else "2038"})")
        detachAll()
        attachAll()
    }

    private fun overlayType(): Int =
        if (DockAccessibilityService.isConnected()) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    private fun typeName(t: Int): String = when (t) {
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY -> "2032/a11y"
        else -> "2038/app"
    }

    private fun addWindow(name: String, view: View, lp: WindowManager.LayoutParams, attempt: Int = 0) {
        // A failed asynchronous SEARCH mount must not resurrect a cancelled search window.
        if (name == "search-panel" && searchPanel !== view) return
        try {
            win().addView(view, lp)
            Log.i(TAG, "$name attached as ${typeName(lp.type)} (attempt ${attempt + 1})")
            return
        } catch (t: Throwable) {
            if (lp.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                Log.w(TAG, "$name: 2032 rejected (${t.javaClass.simpleName}: ${t.message}), fallback 2038")
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                addWindow(name, view, lp, attempt)
                return
            }
            Log.e(TAG, "$name addView failed (attempt ${attempt + 1}/5)", t)
            if (attempt < 4) {
                ui.postDelayed({ addWindow(name, view, lp, attempt + 1) }, 300L shl attempt)
            } else {
                toast("$name 挂载失败：${t.javaClass.simpleName}")
                if (name == "search-panel" && searchPanel === view && panelMode == Mode.SEARCH && state == State.SHOWN) {
                    // Preserve a usable MAIN surface instead of leaving an invisible SEARCH guard.
                    removeSearchPanel()
                    panelMode = Mode.MAIN
                    enterMain()
                    syncDockGuard()
                }
            }
        }
    }

    private fun lpOf(w: Int, h: Int, gravity: Int, flags: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            overlayType(),
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            windowAnimations = 0
            GlassBlurHelper.clearWindowBlur(this)
        }

    /**
     * 不用 FLAG_WATCH_OUTSIDE_TOUCH（会吞掉同屏其它触摸）；
     * V2.0 采用「全屏铺底 + 小白条安全区」：恢复 FLAG_LAYOUT_NO_LIMITS 与 y=0 让模糊底板直达屏幕最底端，
     * 消除底部黑条/断层；控件避开底部安全区并在面板内绘制精致手势小白条提示。
     */
    private fun panelFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun applyPanelBottomAnchor(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.fitInsetsTypes = 0
        }
        lp.y = 0
    }

    private fun newMainPanelLp(): WindowManager.LayoutParams =
        lpOf(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
            panelFlags()
        ).also { applyPanelBottomAnchor(it) }

    private fun newSearchLp(): WindowManager.LayoutParams =
        lpOf(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
            panelFlags()
        ).also { applyPanelBottomAnchor(it) }

    private fun detachView(name: String, v: View?) {
        if (v == null) return
        try {
            win().removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "remove $name failed: ${t.javaClass.simpleName}")
        }
    }

    private fun removeMainPanel() {
        removeQuickStrip()
        val mp = mainPanel
        if (mp != null) {
            mp.animate().cancel()
            mp.setBlurSuppressed(false)
            if (mainPanelAttached) {
                detachView("main-panel", mp)
            }
            mp.alpha = 1f
            mp.translationY = 0f
        }
        mainPanelAttached = false
    }

    private fun removeSearchPanel() {
        searchPanel?.animate()?.cancel()
        detachView("search-panel", searchPanel)
        searchPanel = null
        searchLp = null
        searchAttached = false
    }

    private fun detachAllPanels() {
        homeSnapshot = null
        removeMainPanel()
        removeSearchPanel()
        panelMode = Mode.MAIN
        IconBitmapCache.onDockHidden()
    }

    private fun attachedViews(): List<View> {
        val out = ArrayList<View>(2)
        if (mainPanelAttached) mainPanel?.let { out.add(it) }
        if (searchAttached) searchPanel?.let { out.add(it) }
        return out
    }

    private fun startTouchDaemon() {
        if (!touchDaemonEnabled) {
            cleanupTouchDaemon()
            Log.i(TAG, "built-in corner gesture disabled, skip hd_touchd")
            return
        }
        val cur = touchDaemon
        if (cur != null) {
            if (cur.isRunning() || cur.isStarting()) return
            cur.stop()
            touchDaemon = null
        }
        val d = TouchDaemon(this).apply { sendCornerMask(SettingsActivity.cornerMask(this@DockOverlayService)) }
        d.listener = object : TouchDaemon.Listener {
            override fun onCornerSwipe(left: Boolean) {
                this@DockOverlayService.onSwipeUp(left)
            }

            override fun onBlankTap() {
                this@DockOverlayService.onOutsideTap()
            }
        }
        touchDaemon = d
        try {
            d.start()
        } catch (t: Throwable) {
            Log.e(TAG, "hd_touchd start failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        d.sendPause(isLockedOrScreenOff())
        Log.i(TAG, "hd_touchd started (grab+uinput native daemon)")
    }

    private fun cleanupTouchDaemon() {
        val d = touchDaemon
        touchDaemon = null
        if (d != null) {
            d.stop()
        } else {
            val exec = io ?: return
            exec.execute {
                try {
                    RootShell.exec("pkill -9 -f hd_touchd")
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun applyCornerMask(mask: Int) {
        touchDaemonEnabled = mask != 0
        if (touchDaemonEnabled) {
            startTouchDaemon()
            touchDaemon?.sendCornerMask(mask)
        } else {
            cleanupTouchDaemon()
            Log.i(TAG, "built-in corner gesture disabled, grab released")
        }
    }

    /** 设置页切换主题 / 材质 / 列数 / 键盘后立即同步刷新在屏面板 */
    fun applyThemeAndKeyboard() {
        val p = DockTheme.resolve(this)
        currentPalette = p
        mainPanel?.palette = p
        searchPanel?.palette = p
        if (state == State.SHOWN && mainPanelAttached) {
            mainPanel?.post { syncDockGuard() }
        }
        val sp = searchPanel
        if (sp != null) {
            sp.t9Mode = DockTheme.isKeyboardT9(this)
            refreshSearchCandidates()
        }
    }

    private fun attachPreview() {
        if (preview != null) return
        val pv = DragPreviewView(this)
        pv.alpha = 0f
        preview = pv

        val lp = lpOf(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            Gravity.TOP or Gravity.START,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        )
        addWindow("drag-preview", pv, lp)
    }

    private fun detachPreview() {
        val pv = preview ?: return
        preview = null
        try {
            win().removeViewImmediate(pv)
        } catch (t: Throwable) {
            Log.w(TAG, "remove drag-preview failed: ${t.javaClass.simpleName}")
        }
    }

    private fun removeBackdrop() {
        val v = backdrop ?: return
        backdrop = null
        try {
            win().removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "remove backdrop failed: ${t.javaClass.simpleName}")
        }
    }

    private fun detachAll() {
        animator?.cancel()
        animator = null
        removeBackdrop()
        detachAllPanels()
        detachPreview()
        showUseGuard = false
        windowOnScreen = false
        state = State.HIDDEN
        draggedApp = null
    }

    // ---------------------------------------------------------------- 呼出 / 收起

    private fun onSwipeUp(leftSide: Boolean) {
        if ((SettingsActivity.cornerMask(this) and (if (leftSide) 1 else 2)) == 0) return
        val cfg = resources.configuration
        if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            toast("横屏暂不支持 Dock，请竖屏使用")
            return
        }
        Log.i(TAG, "swipe up from ${if (leftSide) "LEFT" else "RIGHT"} corner (grab swallowed)")
        showDock()
    }

    private fun onOutsideTap() {
        if (state == State.SHOWN) {
            Log.i(TAG, "dismiss by blank tap (guard)")
            hideDock()
            return
        }
        if (state == State.HIDDEN || state == State.DRAGGING || attachedViews().isEmpty()) {
            Log.w(TAG, "BLANK_TAP self-heal: state=$state attached=${attachedViews().size}, force GUARD OFF")
            clearGuard()
        }
    }

    private fun clearGuard() {
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
    }

    private fun syncDockGuard() {
        // Optional UI must never bring down normal app switching or guard handling.
        try { syncQuickStrip() } catch (t: Throwable) {
            Log.w(TAG, "quick-strip layout failed", t)
            removeQuickStrip()
        }
        val tm = touchDaemon ?: return
        if (!guardActive() || !windowOnScreen || state != State.SHOWN) {
            clearGuard()
            return
        }

        if (panelMode == Mode.SEARCH) {
            val sp = searchPanel
            if (sp == null || !sp.isAttachedToWindow) {
                clearGuard()
                return
            }
            val h = if (sp.height > 0) sp.height - sp.sheetTopPx() else dp(SEARCH_PANEL_H_DP)
            val sh = screenHeight()
            val sw = screenWidth()
            val top = (sh - h).coerceAtLeast(0)
            tm.sendGuard(true, 0f, top.toFloat(), sw.toFloat(), sh.toFloat())
            Log.i(TAG, "search guard [0,$top]-[$sw,$sh]")
            return
        }

        val mp = mainPanel
        if (mp == null || !mp.isAttachedToWindow || mp.width <= 0 || mp.height <= 0) {
            clearGuard()
            return
        }
        mp.getLocationOnScreen(tmpLoc)
        val baseX = tmpLoc[0] - mp.translationX.roundToInt()
        val baseY = tmpLoc[1] - mp.translationY.roundToInt()
        val sheetTop = (baseY + mp.sheetTopPx()).coerceAtMost(baseY + mp.height)
        val guardTop = if (quickStrip != null && quickStripY >= 0) minOf(sheetTop, quickStripY) else sheetTop
        guardRect.set(baseX, guardTop, baseX + mp.width, baseY + mp.height)
        if (guardRect.isEmpty) {
            clearGuard()
            return
        }
        tm.sendGuard(
            true,
            guardRect.left.toFloat(),
            guardRect.top.toFloat(),
            guardRect.right.toFloat(),
            guardRect.bottom.toFloat()
        )
        Log.i(TAG, "main guard [${guardRect.left},${guardRect.top}]-[${guardRect.right},${guardRect.bottom}]")
    }

    // Independent shortcut strip: follows the Dock's measured top edge without changing its grid.
    private fun removeQuickStrip() {
        val strip = quickStrip ?: return
        quickStrip = null
        quickStripLp = null
        quickStripY = -1
        strip.animate().cancel()
        detachView("quick-strip", strip)
    }

    private fun syncQuickStrip() {
        val mp = mainPanel
        if (state != State.SHOWN || panelMode != Mode.MAIN || !mainPanelAttached ||
            mp == null || !mp.isAttachedToWindow || mp.height <= 0) {
            removeQuickStrip()
            return
        }
        val apps = QuickShortcuts.selectedApps(this)
        if (apps.isEmpty()) {
            removeQuickStrip()
            return
        }
        mp.getLocationOnScreen(tmpLoc)
        val baseY = tmpLoc[1] - mp.translationY.roundToInt()
        val height = dp(QuickActionStrip.HEIGHT_DP)
        val top = baseY - height
        if (top < 0) {
            removeQuickStrip()
            return
        }
        val existing = quickStrip
        if (existing != null) {
            existing.render(apps, currentPalette, screenWidth())
            val lp = quickStripLp ?: return
            if (quickStripY != top) {
                lp.y = top
                try {
                    win().updateViewLayout(existing, lp)
                    quickStripY = top
                } catch (t: Throwable) {
                    Log.w(TAG, "quick-strip reposition failed", t)
                    removeQuickStrip()
                }
            }
            return
        }
        val strip = QuickActionStrip(this, { onTap(it) }, { hideDock() }, { resetAutoHide() })
        strip.render(apps, currentPalette, screenWidth())
        val lp = lpOf(WindowManager.LayoutParams.MATCH_PARENT, height,
            Gravity.TOP or Gravity.START, panelFlags()).apply {
            y = top
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        // Optional UI must fail closed, with no delayed add/retry after the Dock hides.
        try {
            try {
                win().addView(strip, lp)
            } catch (t: Throwable) {
                if (lp.type != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) throw t
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                win().addView(strip, lp)
            }
            quickStrip = strip
            quickStripLp = lp
            quickStripY = top
        } catch (t: Throwable) {
            Log.w(TAG, "quick-strip attach failed; keeping normal Dock usable", t)
            if (strip.isAttachedToWindow) detachView("quick-strip", strip)
        }
    }

    private fun guardActive(): Boolean = showUseGuard

    private fun isLockedOrScreenOff(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return km?.isKeyguardLocked == true || pm?.isInteractive == false
    }

    private fun showDock() {
        if (isLockedOrScreenOff()) {
            Log.i(TAG, "showDock skipped: locked or screen off")
            hideDock()
            return
        }
        showPanel(Mode.MAIN)
        UpdateChecker.maybeCheck(this)
    }

    private fun showPanel(mode: Mode) {
        val isAutoMode = DockTheme.getMode(this) == DockTheme.MODE_SYSTEM
        val freshSummon = state == State.HIDDEN && !windowOnScreen

        if (freshSummon && isAutoMode) {
            val seq = ++summonSeq
            LiquidGlassEngine.sampleBottomLuminance(activeWm ?: wm, timeoutMs = 140L) { avgL ->
                if (seq != summonSeq || isLockedOrScreenOff()) return@sampleBottomLuminance
                val sysDark = (resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                val resolvedDark = when {
                    avgL == null -> lastAutoIsDark ?: sysDark
                    avgL > 0.56f -> false
                    avgL < 0.44f -> true
                    else -> lastAutoIsDark ?: sysDark
                }
                lastAutoIsDark = resolvedDark
                val lumStr = if (avgL != null) String.format(java.util.Locale.US, "%.2f", avgL) else "n/a"
                Log.d(TAG, "backdropLum avg=$lumStr -> theme=${if (resolvedDark) "dark" else "light"}")
                presentPanel(mode, DockTheme.resolve(this, overrideIsDark = resolvedDark))
            }
            return
        }

        val nextPalette = DockTheme.resolve(this, overrideIsDark = if (isAutoMode) lastAutoIsDark else null)
        val needCaptureBeforeMount = freshSummon && nextPalette.needsLiquidGlassBackdrop

        if (needCaptureBeforeMount) {
            val seq = ++summonSeq
            LiquidGlassEngine.captureBackdropBeforeSummon(activeWm ?: wm) { glassOk ->
                if (seq != summonSeq || isLockedOrScreenOff()) return@captureBackdropBeforeSummon
                Log.i(TAG, "liquidGlass pre-summon capture ok=$glassOk")
                presentPanel(mode, DockTheme.resolve(this, overrideIsDark = if (isAutoMode) lastAutoIsDark else null))
            }
            return
        }

        summonSeq++
        presentPanel(mode, nextPalette)
    }

    private fun presentPanel(mode: Mode, palette: DockTheme.Palette) {
        showUseGuard = touchDaemon?.isRunning() == true
        if (showUseGuard) {
            removeBackdrop()
        } else if (backdrop == null) {
            val v = View(this).apply {
                setBackgroundColor(0x00000000)
                isClickable = true
                setOnClickListener {
                    Log.i(TAG, "dismiss by blank backdrop tap")
                    hideDock()
                }
            }
            val blp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                windowAnimations = 0
                GlassBlurHelper.clearWindowBlur(this)
            }
            backdrop = v
            addWindow("backdrop", v, blp)
        }

        animator?.cancel()
        animator = null
        panelMode = mode
        currentPalette = palette
        when (mode) {
            Mode.MAIN -> enterMain()
            Mode.SEARCH -> enterSearch()
        }

        windowOnScreen = true
        state = State.SHOWN
        Log.i(
            TAG,
            "state -> SHOWN mode=$mode panel=${currentPalette.panelStyle} btn=${currentPalette.buttonStyle} " +
                "cols=${currentPalette.gridColumns} glassBackdrop=${LiquidGlassEngine.hasValidBackdrop()} " +
                "(backdrop=${backdrop != null}, guard=${guardActive()})"
        )

        syncDockGuard()
        ui.postDelayed({ syncDockGuard() }, 210L)

        resetAutoHide()
        ensureFreshData()
    }

    private fun ensureMainPanel(p: DockTheme.Palette): MainDockPanelView {
        val mp = mainPanel ?: MainDockPanelView(this).also {
            it.listener = this
            it.iconLoader = { pkg -> RootController.iconOf(this, pkg) }
            it.onUserInteraction = { resetAutoHide() }
            it.onBackGesture = {
                Log.d(TAG, "gesture -> edge back MAIN -> hideDock")
                hideDock()
            }
            it.setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    Log.d(TAG, "gesture -> KEYCODE_BACK MAIN -> hideDock")
                    hideDock()
                    true
                } else false
            }
            it.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (mainPanelAttached && state == State.SHOWN && panelMode == Mode.MAIN) {
                    syncDockGuard()
                }
            }
            mainPanel = it
        }
        mp.palette = p
        mp.maxHeightPx = (screenHeight() * 0.62f).toInt()
        return mp
    }

    private fun enterMain() {
        val p = currentPalette
        val mp = ensureMainPanel(p)
        mp.windowStopsAboveNavBar = false
        mp.setBlurSuppressed(false)
        val ordered = homeSnapshot ?: AppSorter.sort(this, AppCatalog.orderedApps(RootController.cached())).also { homeSnapshot = it }
        mp.apps = ordered
        mp.resetScroll()

        val fresh = !mainPanelAttached
        if (fresh) {
            val lp = mainPanelLp ?: newMainPanelLp().also { mainPanelLp = it }
            lp.type = overlayType()
            applyPanelBottomAnchor(lp)
            lp.windowAnimations = 0
            GlassBlurHelper.clearWindowBlur(lp)
            mp.alpha = 0f
            mp.translationY = dp(16).toFloat()
            addWindow("main-panel", mp, lp)
            mainPanelAttached = true
            removeSearchPanel()
            mp.animate().cancel()
            mp.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(150L)
                .setInterpolator(enterInterpolator)
                .withEndAction {
                    if (mainPanelAttached && state == State.SHOWN && panelMode == Mode.MAIN) {
                        syncDockGuard()
                    }
                }
                .start()
        } else {
            mp.alpha = 1f
            mp.translationY = 0f
            removeSearchPanel()
        }

        if (AppCatalog.isStale()) loadCatalogAsync()
        mp.post { if (mainPanelAttached && panelMode == Mode.MAIN) syncDockGuard() }
    }

    private fun enterSearch() {
        val p = currentPalette
        removeSearchPanel()

        val sp = SearchPanelView(this)
        sp.listener = this
        sp.iconLoader = { pkg -> RootController.iconOf(this, pkg) }
        sp.palette = p
        sp.windowStopsAboveNavBar = false
        sp.t9Mode = DockTheme.isKeyboardT9(this)
        sp.clearQuery(false)
        sp.candidates = AppCatalog.search("", sp.t9Mode, RootController.cached())
        sp.onUserInteraction = { resetAutoHide() }
        sp.onBackGesture = {
            Log.d(TAG, "gesture -> edge back SEARCH -> MAIN")
            showPanel(Mode.MAIN)
        }
        sp.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                Log.d(TAG, "gesture -> KEYCODE_BACK SEARCH -> MAIN")
                showPanel(Mode.MAIN)
                true
            } else false
        }

        val lp = newSearchLp().also { searchLp = it }
        lp.type = overlayType()
        applyPanelBottomAnchor(lp)
        GlassBlurHelper.clearWindowBlur(lp)
        sp.alpha = 0.78f
        sp.translationY = dp(26).toFloat()
        searchPanel = sp
        searchAttached = true

        // Keep MAIN visible until SEARCH has a measured window; the incoming sheet starts
        // almost opaque to avoid flashing the underlying app during the transition.
        var entered = false
        sp.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (searchPanel !== sp || panelMode != Mode.SEARCH || !sp.isAttachedToWindow) return@addOnLayoutChangeListener
            if (!entered && sp.width > 0 && sp.height > 0) {
                entered = true
                removeMainPanel()
                animateIn(listOf(sp))
            }
            if (state == State.SHOWN) syncDockGuard()
        }
        addWindow("search-panel", sp, lp)
        loadCatalogAsync()
    }

    private fun loadCatalogAsync() {
        val exec = io ?: return
        exec.execute {
            try {
                AppCatalog.refreshIfNeeded(this)
                refreshQuickActions()
                val ordered = AppSorter.sort(this, AppCatalog.orderedApps(RootController.cached()))
                IconBitmapCache.clearMissing()
                IconBitmapCache.prewarm(this, ordered.map { it.pkg }, ICON_PREWARM_COUNT)
                ui.post {
                    if (state == State.DRAGGING) return@post
                    applyHomeRefresh(ordered)
                    if (panelMode == Mode.SEARCH) refreshSearchCandidates()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "catalog refresh failed", t)
            }
        }
    }

    private fun handleFilterChanged() {
        if (state == State.DRAGGING) return
        homeSnapshot = null
        AppCatalog.invalidateCache()
        val exec = io ?: return
        exec.execute {
            try {
                AppCatalog.refreshIfNeeded(this, true)
                refreshQuickActions(true)
                val list = RootController.refresh(this, 60)
                val ordered = AppSorter.sort(this, AppCatalog.orderedApps(list))
                IconBitmapCache.clearMissing()
                IconBitmapCache.prewarm(this, ordered.map { it.pkg }, ICON_PREWARM_COUNT)
                ui.post {
                    if (state == State.DRAGGING) return@post
                    applyHomeRefresh(ordered)
                    if (panelMode == Mode.SEARCH) refreshSearchCandidates()
                    if (mainPanelAttached && state == State.SHOWN && panelMode == Mode.MAIN) syncDockGuard()
                    Log.i(TAG, "filter changed: recents=${list.size} ordered=${ordered.size}")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "filter refresh failed", t)
            }
        }
    }

    fun refreshSearchCandidates() {
        val sp = searchPanel ?: return
        val apps = AppCatalog.search(sp.query, sp.t9Mode, RootController.cached())
        val shortcuts = if (DockTheme.searchOtherShortcuts(this) && sp.query.isNotBlank())
            QuickShortcuts.unselectedSearchApps(this, sp.query) else emptyList()
        sp.candidates = apps + shortcuts
    }

    private fun animateIn(views: List<View>) {
        if (views.isEmpty()) return
        animator?.cancel()
        for (v in views) {
            v.translationY = dp(26).toFloat()
            v.alpha = 0.78f
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = enterInterpolator
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                for (v in views) {
                    v.alpha = 0.78f + 0.22f * f
                    v.translationY = dp(26) * (1f - f)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || state != State.SHOWN) return
                    for (v in views) {
                        v.alpha = 1f
                        v.translationY = 0f
                    }
                    syncDockGuard()
                }
            })
            start()
        }
    }

    private fun hideDock() {
        summonSeq++
        clearGuard()
        removeBackdrop()
        scheduleAutoHide(0L)
        animator?.cancel()
        animator = null
        if (windowOnScreen || state != State.HIDDEN || attachedViews().isNotEmpty()) {
            detachAllPanels()
            windowOnScreen = false
            Log.i(TAG, "state -> HIDDEN (unloaded)")
        }
        LiquidGlassEngine.releaseBackdrop()
        state = State.HIDDEN
        clearGuard()
    }

    /** 拖拽期间隐去卡片与局部模糊但保留窗口挂载，确保触摸流不断开 */
    private fun concealInstant() {
        removeQuickStrip()
        animator?.cancel()
        animator = null
        mainPanel?.animate()?.cancel()
        mainPanel?.setBlurSuppressed(true)
        searchPanel?.animate()?.cancel()
        searchPanel?.setBlurSuppressed(true)
        for (v in attachedViews()) {
            v.alpha = 0f
            v.translationY = 0f
        }
        Log.i(TAG, "concealInstant: panel alpha=0, local blur suppressed")
    }

    private fun scheduleAutoHide(delayMs: Long) {
        ui.removeCallbacks(autoHideRunnable)
        if (delayMs > 0 && state == State.SHOWN) ui.postDelayed(autoHideRunnable, delayMs)
    }

    private fun resetAutoHide() {
        if (state == State.DRAGGING) {
            scheduleAutoHide(0L)
            return
        }
        if (state != State.SHOWN) return
        scheduleAutoHide(AUTO_HIDE_MS)
    }

    private val autoHideRunnable = Runnable {
        if (state == State.SHOWN) {
            Log.i(TAG, "auto hide (idle ${AUTO_HIDE_MS}ms mode=$panelMode)")
            hideDock()
        }
    }

    private fun refreshQuickActions(force: Boolean = false) {
        QuickShortcuts.refreshAsync(this, force) {
            ui.post {
                if (state == State.SHOWN) {
                    if (panelMode == Mode.MAIN) syncDockGuard() else refreshSearchCandidates()
                }
            }
        }
    }

    // Keep the current grid order while visible; update only task metadata.
    private fun applyHomeRefresh(ordered: List<RootController.RecentApp>) {
        if (state == State.DRAGGING) return
        val snap = homeSnapshot
        if (state == State.HIDDEN || snap == null || snap.isEmpty() || (snap.size < 20 && ordered.size >= 20)) {
            if (state == State.SHOWN) homeSnapshot = ordered
            mainPanel?.apps = ordered
        } else {
            // Keep the snapshot untouched until the next summon, even if task IDs change.
        }
    }

    private fun ensureFreshData() {
        refreshQuickActions()
        val age = RootController.cacheAgeMs()
        barRefreshIfStale(age > if (DockAccessibilityService.isConnected()) 15_000L else STALE_MS)
    }

    private fun schedulePreRefresh(@Suppress("UNUSED_PARAMETER") pkg: String) {
        if (state != State.HIDDEN) return
        if (RootController.cacheAgeMs() < 600L) return
        refreshAsync()
    }

    private fun barRefreshIfStale(force: Boolean) {
        if (!force) {
            val cached = RootController.cached()
            applyHomeRefresh(AppSorter.sort(this, AppCatalog.orderedApps(cached)))
            if (panelMode == Mode.SEARCH) refreshSearchCandidates()
            return
        }
        refreshAsync()
    }

    private fun refreshAsync() {
        if (state == State.DRAGGING) return
        if (!refreshing.compareAndSet(false, true)) return
        val exec = io ?: run { refreshing.set(false); return }
        exec.execute {
            try {
                val list = RootController.refresh(this, 60)
                val ordered = AppSorter.sort(this, AppCatalog.orderedApps(list))
                ui.post {
                    refreshing.set(false)
                    applyHomeRefresh(ordered)
                    if (panelMode == Mode.SEARCH) refreshSearchCandidates()
                }
            } catch (t: Throwable) {
                refreshing.set(false)
                Log.e(TAG, "refreshAsync failed", t)
            }
        }
    }

    // ---------------------------------------------------------------- 面板回调

    override fun onTap(app: RootController.RecentApp) {
        if (QuickShortcuts.isShortcut(app)) {
            val opened = QuickShortcuts.launch(this, app)
            hideDock()
            if (!opened) toast("快捷启动失败：${app.label}，应用版本可能不支持")
            return
        }
        val fromSearch = panelMode == Mode.SEARCH && searchPanel?.query?.isNotBlank() == true
        Log.i(TAG, "tap ${app.pkg} taskId=${app.taskId}")
        hideDock()
        val exec = io ?: return
        exec.execute {
            val ok = try {
                RootController.switchTo(this, app)
            } catch (t: Throwable) {
                Log.e(TAG, "switchTo failed", t)
                false
            }
            var verified = ok
            var confirmed = ok
            if (!verified) {
                // HyperOS 上 am start 可能在任务前置或动画未完成时返回 false，先复检前台避免误报
                verified = RootController.waitForeground(app.pkg, 450) ||
                    RootController.foregroundPackage() == app.pkg
                confirmed = verified
                if (!verified) {
                    verified = try {
                        val launchIntent = packageManager.getLaunchIntentForPackage(app.pkg)
                        if (launchIntent != null) {
                            launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launchIntent)
                            confirmed = RootController.waitForeground(app.pkg, 400) ||
                                RootController.foregroundPackage() == app.pkg
                            true
                        } else {
                            false
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "onTap fallback startActivity failed: ${app.pkg}", t)
                        false
                    }
                }
            }
            Log.i(TAG, "switch ${app.pkg} -> raw=$ok verified=$verified")
            if (verified) {
                if (confirmed) AppSorter.recordLaunch(this, app.pkg, fromSearch)
            } else {
                ui.post { toast("切换失败：${app.label}") }
            }
            ui.postDelayed({ refreshAsync() }, 500)
        }
    }

    override fun onTapApp(app: RootController.RecentApp) {
        onTap(app)
    }

    override fun onOpenSettings() {
        openSettings()
    }

    private fun openSettings() {
        Log.i(TAG, "openSettings triggered")
        hideDock()
        val exec = io
        if (exec == null) {
            startSettingsFallback()
            return
        }
        exec.execute {
            val ok = try {
                RootShell.run("am start -n $packageName/.SettingsActivity --activity-reorder-to-front")
            } catch (_: Throwable) {
                false
            }
            Log.i(TAG, "openSettings root am start -> $ok")
            if (!ok) ui.post { startSettingsFallback() }
        }
    }

    private fun startSettingsFallback() {
        try {
            val intent = Intent(this, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "openSettings fallback failed", t)
        }
    }

    override fun onOpenSearch() {
        if (state != State.SHOWN || panelMode != Mode.MAIN) return
        Log.i(TAG, "open search panel")
        showPanel(Mode.SEARCH)
    }

    override fun onCollapseToDock() {
        if (state != State.SHOWN) return
        Log.i(TAG, "search collapse -> main panel")
        showPanel(Mode.MAIN)
    }

    override fun onQueryChanged(query: String, t9Mode: Boolean) {
        refreshSearchCandidates()
        resetAutoHide()
    }

    override fun onKeyboardModeChanged(t9Mode: Boolean) {
        DockTheme.setKeyboardT9(this, t9Mode)
        Log.i(TAG, "search keyboard t9=$t9Mode")
    }

    override fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float) {
        if (QuickShortcuts.isShortcut(app)) return
        state = State.DRAGGING
        scheduleAutoHide(0L)
        draggedApp = app
        removeBackdrop()

        val active: View? = when (panelMode) {
            Mode.MAIN -> mainPanel
            Mode.SEARCH -> searchPanel
        }
        val bounds = RectF()
        if (active != null) {
            val loc = IntArray(2)
            active.getLocationOnScreen(loc)
            bounds.set(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + active.width).toFloat(), (loc[1] + active.height).toFloat()
            )
        }
        concealInstant()
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
        attachPreview()
        val pv = preview
        if (pv != null) {
            pv.cancelStrip = true
            pv.dockBounds = bounds
            pv.dragIcon = app.icon ?: RootController.iconOf(this, app.pkg)
            pv.dragLabel = app.label
            pv.fingerX = rawX
            pv.fingerY = rawY
            pv.zone = pv.zoneAt(rawX, rawY)
            pv.alpha = 1f
        }
        Log.i(
            TAG,
            "state -> DRAGGING mode=$panelMode app=${app.pkg} taskId=${app.taskId} rawY=$rawY zone=${pv?.zone}"
        )
    }

    override fun onDragMove(rawX: Float, rawY: Float) {
        val pv = preview ?: return
        pv.fingerX = rawX
        pv.fingerY = rawY
        val z = pv.zoneAt(rawX, rawY)
        if (pv.zone != z) {
            pv.zone = z
            Log.i(TAG, "drag zone -> $z rawY=$rawY ratio=${"%.3f".format(rawY / screenHeight())}")
        }
    }

    override fun onDragEnd(rawX: Float, rawY: Float) {
        val z = preview?.zoneAt(rawX, rawY) ?: DragPreviewView.Zone.CANCEL
        finishDrag(z)
    }

    override fun onDragCancel() {
        finishDrag(DragPreviewView.Zone.CANCEL)
    }

    private fun finishDrag(z: DragPreviewView.Zone) {
        val app = draggedApp
        draggedApp = null
        state = State.SHOWN

        preview?.let {
            it.zone = DragPreviewView.Zone.NONE
            it.alpha = 0f
            it.dragIcon = null
            it.dragLabel = ""
        }
        detachPreview()
        Log.i(TAG, "drag end zone=$z app=${app?.pkg} taskId=${app?.taskId}")
        hideDock()

        val exec = io
        if (app == null || exec == null) return

        when (z) {
            DragPreviewView.Zone.MINI -> exec.execute { doMiniWindow(app) }
            DragPreviewView.Zone.TOP_SPLIT -> exec.execute { doSplitUpper(app) }
            DragPreviewView.Zone.BOTTOM_SPLIT -> exec.execute { doSplitLower(app) }
            else -> Log.i(TAG, "drag cancelled, no action (zone=$z)")
        }
    }

    // ---------------------------------------------------------------- 中区：原生小窗

    private fun doMiniWindow(app: RootController.RecentApp) {
        val beforeIds = try { MiniWindow.freeformTaskIds().toSet() } catch (_: Throwable) { emptySet() }
        val ok = try {
            MiniWindow.openWithRetry(app, this) { newTaskId ->
                Log.i(TAG, "taskId rebound ${app.taskId} -> $newTaskId")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "MiniWindow threw", t)
            false
        }
        var verified = ok
        if (!verified) {
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
            val afterIds = try { MiniWindow.freeformTaskIds().toSet() } catch (_: Throwable) { emptySet() }
            verified = (app.taskId > 0 && app.taskId in afterIds) || (afterIds - beforeIds).isNotEmpty()
        }
        Log.i(TAG, "MiniWindow result for ${app.pkg}: raw=$ok verified=$verified freeform=${MiniWindow.freeformTaskIds()}")

        if (verified) {
            AppSorter.recordLaunch(this, app.pkg)
            Log.d(TAG, "miniWindow opened silently: ${app.label}")
        } else {
            ui.post { toast("${app.label} 小窗失败：任务可能已被系统回收") }
        }
        ui.postDelayed({ refreshAsync() }, 700)
    }

    // ---------------------------------------------------------------- 上区：原生分屏（目标在上）

    private fun doSplitUpper(app: RootController.RecentApp) {
        val fg = RootController.foregroundPackage()
        if (isHome(fg) || fg == null) {
            ui.post { toast("桌面不支持分屏：请先打开一个应用，再从它上面呼出 Dock") }
            return
        }

        val ok = try {
            SplitWindow.start(this, app.pkg)
        } catch (t: Throwable) {
            Log.e(TAG, "SplitWindow threw", t)
            false
        }
        Log.i(TAG, "SplitWindow(upper target=${app.pkg} orig=$fg) -> $ok\n${SplitWindow.splitSnapshot()}")

        var verified = ok
        if (!verified) {
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
            val snap = try { SplitWindow.splitSnapshot() } catch (_: Throwable) { "" }
            verified = snap.contains(app.pkg)
        }
        if (verified) {
            AppSorter.recordLaunch(this, app.pkg)
            Log.d(TAG, "split(upper) ok silently: ${app.label}")
        } else {
            ui.post { toast("分屏未生效：${app.label}") }
        }
        ui.postDelayed({ refreshAsync() }, 900)
    }

    // ---------------------------------------------------------------- 下区：原应用在上、目标在下

    private fun doSplitLower(app: RootController.RecentApp) {
        val origPkg = RootController.foregroundPackage()
        if (origPkg == null || isHome(origPkg)) {
            ui.post { toast("桌面不支持分屏：请先打开一个应用，再从它上面呼出 Dock") }
            return
        }
        Log.i(TAG, "split(lower) start: orig=$origPkg target=${app.pkg}")

        val switched = try {
            RootController.switchTo(this, app)
        } catch (t: Throwable) {
            Log.e(TAG, "split(lower) switchTo threw", t)
            false
        }
        val fgOk = switched || RootController.waitForeground(app.pkg, 900)
        if (!fgOk) {
            ui.post { toast("分屏失败：${app.label} 未能切到前台") }
            return
        }

        val ok = try {
            SplitWindow.start(this, origPkg)
        } catch (t: Throwable) {
            Log.e(TAG, "SplitWindow threw", t)
            false
        }
        Log.i(
            TAG,
            "SplitWindow(lower orig=$origPkg target=${app.pkg}) -> $ok\n${SplitWindow.splitSnapshot()}"
        )

        var verified = ok
        if (!verified) {
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
            val snap = try { SplitWindow.splitSnapshot() } catch (_: Throwable) { "" }
            verified = snap.contains(origPkg) && snap.contains(app.pkg)
        }
        if (verified) {
            AppSorter.recordLaunch(this, app.pkg)
            Log.d(TAG, "split(lower) ok silently: ${app.label}")
        } else {
            ui.post { toast("分屏未生效：${app.label}") }
        }
        ui.postDelayed({ refreshAsync() }, 900)
    }

    // ---------------------------------------------------------------- 工具

    private fun screenHeight(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val h = wm.currentWindowMetrics.bounds.height()
            if (h > 0) return h
        }
        return resources.displayMetrics.heightPixels
    }

    private fun screenWidth(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val w = wm.currentWindowMetrics.bounds.width()
            if (w > 0) return w
        }
        return resources.displayMetrics.widthPixels
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
