package com.hyperdock.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 悬浮层主服务（V1.5.2 · 三态面板 NORMAL / ALL_APPS / SEARCH + 固定窗口可扩展宿主 ExpandablePanelHost + 图标位图缓存 + 应用屏蔽过滤）。
 *
 * <p>生命周期状态机：{@code HIDDEN → SHOWN → DRAGGING → HIDDEN}；
 * SHOWN 期间由 {@code panelMode} 决定当前面板：
 * <ul>
 *   <li>NORMAL：panelHost 内 dockBar 可见 + actionBar（allAppsActive=false）；</li>
 *   <li>ALL_APPS：同一 panelHost 内 dockBar 隐藏 + allAppsView 可见 + actionBar（allAppsActive=true）；</li>
 *   <li>SEARCH：全宽底部 searchPanel，卸载 panelHost。</li>
 * </ul>
 * NORMAL ↔ ALL_APPS 只切内部可见性与高度动画、不重建窗口、不触发 WindowManager 重新测量，底部三钮纹丝不动；
 * 所有悬浮窗仅在 SHOWN / DRAGGING 期间按需挂载，收起后全部 removeViewImmediate，空闲窗口数为 0。
 */
class DockOverlayService : Service(),
    DockBarView.Listener,
    BottomActionBarView.Listener,
    AllAppsView.Listener,
    SearchPanelView.Listener {

    companion object {
        const val TAG = "HyperDock"
        private const val CHANNEL_ID = "hyperdock_dock"
        private const val NOTIF_ID = 4721

        /** 调试入口：不经过热区直接呼出 Dock */
        const val ACTION_SHOW_DOCK = "com.hyperdock.action.SHOW_DOCK"

        /** 外部唤起（点击图标 / EdgeX 等第三方手势软件）：未显示则弹出，已显示则收起 */
        const val ACTION_TOGGLE_DOCK = "com.hyperdock.action.TOGGLE_DOCK"

        /** 呼出后无操作自动收起 */
        private const val AUTO_HIDE_MS = 8_000L

        /** 缓存超过这个年龄，呼出时立刻补刷新 */
        private const val STALE_MS = 2_500L

        /** panelHost 窗口距屏幕底部的偏移（底栏 actionBar 落点） */
        private const val PANEL_HOST_Y_DP = 24

        /** Dock / AllApps 卡片距屏幕底部的设计落点（用于计算 allAppsView 最大高度） */
        private const val DOCK_SHOWN_Y_DP = 84

        /** 搜索面板未测量前的预期高度：86 + 44 + 196 + 24 dp */
        private const val SEARCH_PANEL_H_DP = 350

        /** 后台静默预热的图标数量（= 全部应用首屏 7 行 × 5 列） */
        private const val ICON_PREWARM_COUNT = 35

        /** 启动后延迟预热图标的毫秒数 */
        private const val ICON_PREWARM_DELAY_MS = 1_500L

        /** "桌面"的判定集合（仅用于分屏前置校验：桌面不参与分屏） */
        private val HOME_PKGS = setOf("com.miui.home", "com.miui.personalassistant")

        private fun isHome(pkg: String?): Boolean =
            pkg != null && (pkg in HOME_PKGS || pkg.startsWith("com.miui.home."))

        @Volatile
        private var runningFlag = false

        /** 当前存活的实例，无障碍宿主变化时用它重建窗口 */
        @Volatile
        private var hostListener: DockOverlayService? = null

        /** 全局是否启用内置底角手势（V1.3 恢复默认 true：自带底角手势为主力，外部手势备用） */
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

        /** 屏蔽名单 / 系统隐藏过滤变更后：后台重拉最近任务并同步刷新各面板（含显示态）。 */
        @JvmStatic
        fun onFilterChanged() {
            val svc = hostListener ?: return
            svc.ui.post { svc.handleFilterChanged() }
        }
    }

    private enum class State { HIDDEN, SHOWN, DRAGGING }

    private enum class Mode { NORMAL, ALL_APPS, SEARCH }

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var io: ExecutorService? = null

    /** 真正用来挂窗口的 WindowManager（2032 无障碍宿主优先，退回服务自身 2038） */
    private var activeWm: WindowManager? = null

    private fun win(): WindowManager = activeWm ?: wm

    private var touchDaemon: TouchDaemon? = null

    /** NORMAL / ALL_APPS 共用单窗口容器：固定窗口尺寸的可扩展面板宿主 */
    private var panelHost: ExpandablePanelHost? = null
    private var panelHostLp: WindowManager.LayoutParams? = null
    private var panelHostAttached = false

    private var dockBar: DockBarView? = null
    private var actionBar: BottomActionBarView? = null
    private var allAppsView: AllAppsView? = null
    private var searchPanel: SearchPanelView? = null

    private var searchAttached = false
    private var searchLp: WindowManager.LayoutParams? = null

    private var preview: DragPreviewView? = null
    private var backdrop: View? = null

    @Volatile
    private var state = State.HIDDEN

    /** 当前 SHOWN 期间显示的面板类型 */
    private var panelMode = Mode.NORMAL

    /** 无障碍宿主是否已初始化（attachAll 只需做一次） */
    private var hostReady = false

    /** 本次显示周期由谁负责「点空白收起」：true=hd_touchd GUARD，false=透明点击背板（二选一） */
    private var showUseGuard = false

    /** 面板窗口此刻是否在屏幕内（与拖拽期间 alpha=0 但窗口保留在屏内区分） */
    private var windowOnScreen = false

    private var draggedApp: RootController.RecentApp? = null

    private val refreshing = AtomicBoolean(false)
    private var animator: ValueAnimator? = null
    private val guardRect = Rect()

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate() {
        super.onCreate()
        // V1.5.2：尽早初始化应用屏蔽/系统隐藏过滤（前台查询 O(1) 内存命中）
        AppFilterManager.init(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        io = Executors.newSingleThreadExecutor { r -> Thread(r, "hyperdock-io") }
        // 恢复设置页开关（默认开启内置底角手势）
        touchDaemonEnabled = SettingsActivity.touchDaemonEnabled(this)
        // 预热：先把最近任务缓存填好，第一次呼出不用等 su
        io?.execute { warmUp() }
        // V1.5.1：延迟 1.5s 后台静默预热「全部应用」首屏 35 个图标，消除首次切入的图标闪现
        ui.postDelayed({
            val exec = io ?: return@postDelayed
            exec.execute {
                try {
                    AppCatalog.refreshIfNeeded(this)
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
                ui.postDelayed({ showDock() }, 400)
            }
            ACTION_TOGGLE_DOCK -> {
                Log.i(TAG, "toggle via intent (external summon)")
                ui.post {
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
        ui.removeCallbacksAndMessages(null)
        detachAll()
        // 守护进程要先断：关 stdin 触发 EOF，daemon 立即释放 grab、销毁 uinput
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
        // 先保留横屏隐藏逻辑，再把新主题同步到各 View
        if (state != State.HIDDEN) hideDock()
        val p = DockTheme.resolve(this, newConfig)
        panelHost?.palette = p
        dockBar?.palette = p
        actionBar?.palette = p
        allAppsView?.palette = p
        searchPanel?.palette = p
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 系统内存紧张：图标缓存裁剪到 12 张（≈0.75MB）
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
            // 探测分屏重载签名（仅反射枚举，不调用）
            try {
                SplitWindow.probe()
            } catch (_: Throwable) {
            }
            // 预热全机应用目录（纯文本索引，不缓存图标）
            try {
                AppCatalog.refreshIfNeeded(this)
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
            .setContentText("轻量常驻 · 外部手势 / 桌面图标唤起 Dock")
            .setSmallIcon(R.drawable.ic_stat_dock)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()

        startForeground(NOTIF_ID, n)
    }

    // ---------------------------------------------------------------- 挂载

    private fun attachAll() {
        activeWm = DockAccessibilityService.overlayWindowManager() ?: wm
        hostReady = true
        Log.i(TAG, "attachAll with wm=${if (activeWm === wm) "app" else "a11y-overlay"}")
        startTouchDaemon()
        // panelHost / SearchPanel / DragPreviewView / 透明点击背板均按需挂载、用完立即卸载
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
        }

    /** 不用 FLAG_WATCH_OUTSIDE_TOUCH：实测它会吞掉同屏其它触摸。 */
    private fun panelFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun newPanelHostLp(): WindowManager.LayoutParams =
        lpOf(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            panelFlags()
        )

    private fun newSearchLp(): WindowManager.LayoutParams =
        lpOf(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
            panelFlags()
        )

    private fun relayout(name: String, v: View, lp: WindowManager.LayoutParams) {
        try {
            win().updateViewLayout(v, lp)
        } catch (t: Throwable) {
            Log.w(TAG, "updateViewLayout($name) failed: ${t.javaClass.simpleName}")
        }
    }

    private fun detachView(name: String, v: View?) {
        if (v == null) return
        try {
            win().removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "remove $name failed: ${t.javaClass.simpleName}")
        }
    }

    private fun removePanelHost() {
        val host = panelHost
        if (host != null) {
            host.cancelAnimator()
            if (panelHostAttached) {
                detachView("panel-host", host)
            }
            host.alpha = 1f
            host.translationY = 0f
            host.resetToNormalImmediate()
        }
        panelHostAttached = false
    }

    private fun removeSearchPanel() {
        detachView("search-panel", searchPanel)
        searchPanel = null
        searchLp = null
        searchAttached = false
    }

    private fun detachAllPanels() {
        removePanelHost()
        removeSearchPanel()
        panelMode = Mode.NORMAL
        // 收起后把图标缓存从峰值 120 张裁剪回 35 张（≈2.2MB），保留首屏预热
        IconBitmapCache.onDockHidden()
    }

    private fun attachedViews(): List<View> {
        val out = ArrayList<View>(2)
        if (panelHostAttached) panelHost?.let { out.add(it) }
        if (searchAttached) searchPanel?.let { out.add(it) }
        return out
    }

    /**
     * 内置底角触发 —— EVIOCGRAB + uinput 原生守护进程（默认开启）。
     */
    private fun startTouchDaemon() {
        if (!touchDaemonEnabled) {
            cleanupTouchDaemon()
            Log.i(TAG, "built-in corner gesture disabled, skip hd_touchd")
            return
        }
        val cur = touchDaemon
        if (cur != null) {
            // 已在运行 / 正在启动：直接复用，避免出现两个实例互相 pkill + 看门狗互斗
            if (cur.isRunning() || cur.isStarting()) return
            cur.stop()
            touchDaemon = null
        }
        val d = TouchDaemon(this)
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
        Log.i(TAG, "hd_touchd started (grab+uinput native daemon)")
    }

    /** 彻底停止并清理 hd_touchd（关闭内置手势 / 服务进入轻量模式时） */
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

    /** 设置页开关切换后调用：开则拉起 daemon，关则停止并释放 grab。 */
    fun applyTouchDaemonEnabled(enabled: Boolean) {
        touchDaemonEnabled = enabled
        if (enabled) {
            startTouchDaemon()
        } else {
            cleanupTouchDaemon()
            Log.i(TAG, "built-in corner gesture disabled, grab released")
        }
    }

    /** 设置页切换主题 / 默认键盘后调用：同步刷新所有在屏 View */
    fun applyThemeAndKeyboard() {
        val p = DockTheme.resolve(this)
        panelHost?.palette = p
        dockBar?.palette = p
        actionBar?.palette = p
        allAppsView?.palette = p
        searchPanel?.palette = p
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
        val cfg = resources.configuration
        if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            toast("横屏暂不支持 Dock，请竖屏使用")
            return
        }
        Log.i(TAG, "swipe up from ${if (leftSide) "LEFT" else "RIGHT"} corner (grab swallowed)")
        showDock()
    }

    /** 点面板之外的空白：收起（仅内置手势开启时由 GUARD 触发；否则由背板负责）。 */
    private fun onOutsideTap() {
        if (state == State.SHOWN) {
            Log.i(TAG, "dismiss by blank tap (guard)")
            hideDock()
            return
        }
        // V1.5.3 自愈兜底：已收起 / 拖拽中 / 无任何可见面板却收到 BLANK_TAP 时，强制补发 GUARD OFF，轻点一次即可解锁触控
        if (state == State.HIDDEN || state == State.DRAGGING || attachedViews().isEmpty()) {
            Log.w(TAG, "BLANK_TAP self-heal: state=$state attached=${attachedViews().size}, force GUARD OFF")
            clearGuard()
        }
    }

    /** 无条件向 hd_touchd 下发 GUARD OFF（幂等，不受任何状态提前 return 阻断）。 */
    private fun clearGuard() {
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
    }

    /**
     * 把当前面板的可见屏幕矩形交给内置触摸监视器（仅在 hd_touchd 开启时有效），供 GUARD 兜底。
     * NORMAL / ALL_APPS：读取 ExpandablePanelHost 当前可见卡片 + 底栏的精确边界（上方透明区不拦截空白点击）；SEARCH：底部全宽面板。
     */
    private fun syncDockGuard() {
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
            val h = if (sp.height > 0) sp.height else dp(SEARCH_PANEL_H_DP)
            val sh = screenHeight()
            val sw = screenWidth()
            val top = sh - h
            tm.sendGuard(true, 0f, top.toFloat(), sw.toFloat(), sh.toFloat())
            Log.i(TAG, "search guard [0,$top]-[$sw,$sh]")
            return
        }

        updateGuardFromHost()
    }

    /** 用 ExpandablePanelHost.getVisibleScreenRect 实时更新 GUARD 矩形（面板可见区域变化时回调）。 */
    private fun updateGuardFromHost() {
        val tm = touchDaemon ?: return
        // V1.5.3 强制状态守卫：仅 SHOWN 且 NORMAL/ALL_APPS 且面板已挂载时允许下发 GUARD ON；其余情况一律清 GUARD
        if (state != State.SHOWN || !guardActive() || !windowOnScreen ||
            (panelMode != Mode.NORMAL && panelMode != Mode.ALL_APPS)
        ) {
            clearGuard()
            return
        }
        val host = panelHost
        if (host == null || !host.isAttachedToWindow) {
            clearGuard()
            return
        }
        if (!host.getVisibleScreenRect(guardRect)) {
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
        Log.i(TAG, "panel guard [${guardRect.left},${guardRect.top}]-[${guardRect.right},${guardRect.bottom}] mode=$panelMode")
    }

    /** 本次呼出是否走原生 GUARD（hd_touchd 在跑）：是则不再叠加全屏点击背板 */
    private fun guardActive(): Boolean = showUseGuard

    private fun showDock() = showPanel(Mode.NORMAL)

    /**
     * 显示 / 切换面板：
     * - hd_touchd 未运行时挂透明点击背板（2032）承接「点空白收起」；
     * - hd_touchd 运行时由 GUARD 负责空白点击，不挂背板，两种机制严格二选一。
     */
    private fun showPanel(mode: Mode) {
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
            }
            backdrop = v
            addWindow("backdrop", v, blp)
        }

        animator?.cancel()
        animator = null
        panelMode = mode
        when (mode) {
            Mode.NORMAL -> enterNormal()
            Mode.ALL_APPS -> enterAllApps()
            Mode.SEARCH -> enterSearch()
        }

        windowOnScreen = true
        state = State.SHOWN
        Log.i(TAG, "state -> SHOWN mode=$mode (backdrop=${backdrop != null}, guard=${guardActive()})")

        syncDockGuard()
        ui.postDelayed({ syncDockGuard() }, 210L)

        scheduleAutoHide(AUTO_HIDE_MS)
        ensureFreshData()
    }

    /**
     * 懒创建 NORMAL / ALL_APPS 共用的可扩展面板宿主 ExpandablePanelHost(this, dockBar, allAppsView, actionBar)：
     * 底部三钮锁死在容器最底端，上方卡片区域通过 Canvas 裁剪 + 高度插值平滑扩展/收缩，全程 0 requestLayout。
     */
    private fun ensurePanelHost(p: DockTheme.Palette): ExpandablePanelHost {
        val bar = dockBar ?: DockBarView(this).also {
            it.listener = this
            dockBar = it
        }
        val av = allAppsView ?: AllAppsView(this).also {
            it.listener = this
            it.iconLoader = { pkg -> RootController.iconOf(this, pkg) }
            allAppsView = it
        }
        val ab = actionBar ?: BottomActionBarView(this).also {
            it.listener = this
            actionBar = it
        }

        val host = panelHost ?: ExpandablePanelHost(this, bar, av, ab).also {
            it.onBlankTap = { hideDock() }
            it.onVisibleBoundsChanged = { updateGuardFromHost() }
            it.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (panelHostAttached && state == State.SHOWN && panelMode != Mode.SEARCH) updateGuardFromHost()
            }
            panelHost = it
        }

        host.palette = p
        bar.palette = p
        av.palette = p
        ab.palette = p
        av.maxHeightPx = (screenHeight() * 0.75f - dp(DOCK_SHOWN_Y_DP)).toInt()
        return host
    }

    /** 挂载 panelHost 窗口（已挂则复用，不重建）；显式关闭窗口动画，避免 WindowManager 自带动画干扰扩展过渡 */
    private fun attachPanelHost(host: ExpandablePanelHost) {
        if (panelHostAttached) return
        val lp = panelHostLp ?: newPanelHostLp().also { panelHostLp = it }
        lp.y = dp(PANEL_HOST_Y_DP)
        lp.windowAnimations = 0
        addWindow("panel-host", host, lp)
        panelHostAttached = true
    }

    private fun enterNormal() {
        val p = DockTheme.resolve(this)
        val host = ensurePanelHost(p)
        val bar = dockBar!!
        val ab = actionBar!!

        bar.apps = RootController.cached()
        bar.resetScroll()
        ab.allAppsActive = false

        val fresh = !panelHostAttached
        if (fresh) {
            // 初次呼出 / 从 SEARCH 返回：先锁定常态高度再挂载
            host.resetToNormalImmediate()
            host.alpha = 1f
            host.translationY = 0f
            attachPanelHost(host)
            // 先挂 panelHost 再移除 searchPanel，减少窗口切换空窗帧
            removeSearchPanel()
            host.playInitialSummonAnim()
        } else {
            // 已在屏内：直接锁定常态高度，绝不重建窗口
            host.resetToNormalImmediate()
            host.alpha = 1f
            host.translationY = 0f
            removeSearchPanel()
        }
        host.post { if (panelHostAttached && panelMode == Mode.NORMAL) updateGuardFromHost() }
    }

    private fun enterAllApps() {
        val p = DockTheme.resolve(this)
        val host = ensurePanelHost(p)
        val av = allAppsView!!

        // 先同步赋值：AppCatalog 已加载时直接满图无等待（图标命中 IconBitmapCache，未命中的异步补齐）
        av.apps = AppCatalog.orderedApps(RootController.cached())
        av.resetScroll()

        val fresh = !panelHostAttached
        if (fresh) {
            host.resetToNormalImmediate()
            host.alpha = 1f
            host.translationY = 0f
            attachPanelHost(host)
            removeSearchPanel()
            host.post {
                if (panelHostAttached && panelMode == Mode.ALL_APPS) {
                    host.setExpanded(true, animate = false)
                    updateGuardFromHost()
                }
            }
        } else {
            host.setExpanded(true, animate = true)
        }

        // 仅当目录过期时才在后台线程异步刷新并 diff 更新
        if (AppCatalog.isStale()) loadCatalogAsync()
    }

    private fun enterSearch() {
        val p = DockTheme.resolve(this)
        panelHost?.cancelAnimator()
        removeSearchPanel()

        val sp = SearchPanelView(this)
        sp.listener = this
        sp.iconLoader = { pkg -> RootController.iconOf(this, pkg) }
        sp.palette = p
        sp.t9Mode = DockTheme.isKeyboardT9(this)
        sp.clearQuery(false)
        sp.candidates = AppCatalog.search("", sp.t9Mode, RootController.cached())
        val lp = newSearchLp().also { searchLp = it }
        lp.y = 0
        sp.alpha = 0f
        sp.translationY = dp(18).toFloat()
        // 先挂载 searchPanel 再移除 panelHost，减少窗口切换空窗帧
        addWindow("search-panel", sp, lp)
        searchPanel = sp
        searchAttached = true

        removePanelHost()
        animateIn(listOf(sp))
        loadCatalogAsync()
    }

    /** 后台刷新全机应用目录；扫描完毕若仍在对应面板再回填，避免主线程卡顿 */
    private fun loadCatalogAsync() {
        val exec = io ?: return
        exec.execute {
            try {
                AppCatalog.refreshIfNeeded(this)
                val ordered = AppCatalog.orderedApps(RootController.cached())
                IconBitmapCache.clearMissing()
                IconBitmapCache.prewarm(this, ordered.map { it.pkg }, ICON_PREWARM_COUNT)
                ui.post {
                    if (state == State.DRAGGING) return@post
                    when (panelMode) {
                        Mode.ALL_APPS -> allAppsView?.apps = ordered
                        Mode.SEARCH -> refreshSearchCandidates()
                        Mode.NORMAL -> Unit
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "catalog refresh failed", t)
            }
        }
    }

    /** 屏蔽名单 / 系统隐藏过滤变更后：后台重拉最近任务，并同步刷新三个面板的数据源。 */
    private fun handleFilterChanged() {
        if (state == State.DRAGGING) return
        AppCatalog.invalidateCache()
        val exec = io ?: return
        exec.execute {
            try {
                AppCatalog.refreshIfNeeded(this, true)
                val list = RootController.refresh(this, 60)
                val ordered = AppCatalog.orderedApps(list)
                IconBitmapCache.clearMissing()
                IconBitmapCache.prewarm(this, ordered.map { it.pkg }, ICON_PREWARM_COUNT)
                ui.post {
                    if (state == State.DRAGGING) return@post
                    dockBar?.apps = list
                    allAppsView?.apps = ordered
                    if (panelMode == Mode.SEARCH) refreshSearchCandidates()
                    if (panelHostAttached && state == State.SHOWN && panelMode != Mode.SEARCH) updateGuardFromHost()
                    Log.i(TAG, "filter changed: recents=${list.size} ordered=${ordered.size}")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "filter refresh failed", t)
            }
        }
    }

    private fun refreshSearchCandidates() {
        val sp = searchPanel ?: return
        sp.candidates = AppCatalog.search(sp.query, sp.t9Mode, RootController.cached())
    }

    private fun animateIn(views: List<View>) {
        if (views.isEmpty()) return
        animator?.cancel()
        for (v in views) {
            v.translationY = dp(18).toFloat()
            v.alpha = 0f
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                for (v in views) {
                    v.alpha = f
                    v.translationY = dp(18) * (1f - f)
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

    /** 完整收起：先立即卸背板，淡出结束后卸载所有悬浮窗（空闲窗口数保持 0）。 */
    private fun hideDock() {
        // V1.5.3：GUARD OFF 不受「已在 HIDDEN」提前 return 阻断，入口先无条件清一次
        clearGuard()
        removeBackdrop()
        scheduleAutoHide(0L)
        animator?.cancel()
        animator = null
        panelHost?.cancelAnimator()
        // 先卸载所有悬浮窗（removeViewImmediate），再落 HIDDEN，最后显式补发 GUARD OFF
        if (windowOnScreen || state != State.HIDDEN || attachedViews().isNotEmpty()) {
            detachAllPanels()
            windowOnScreen = false
            Log.i(TAG, "state -> HIDDEN (unloaded)")
        }
        state = State.HIDDEN
        clearGuard()
    }

    /**
     * 只把内容抹掉、窗口留在原位 —— 拖拽期间必须用这个。
     * NORMAL / ALL_APPS 直接置 panelHost.alpha=0（卡片与底栏一起隐藏，触摸流不断开）。
     */
    private fun concealInstant() {
        animator?.cancel()
        animator = null
        panelHost?.cancelAnimator()
        for (v in attachedViews()) {
            v.alpha = 0f
            v.translationY = 0f
        }
    }

    private fun scheduleAutoHide(delayMs: Long) {
        ui.removeCallbacks(autoHideRunnable)
        if (delayMs > 0) ui.postDelayed(autoHideRunnable, delayMs)
    }

    private val autoHideRunnable = Runnable {
        if (state == State.SHOWN) {
            Log.i(TAG, "auto hide (idle ${AUTO_HIDE_MS}ms)")
            hideDock()
        }
    }

    private fun ensureFreshData() {
        val age = RootController.cacheAgeMs()
        barRefreshIfStale(age > if (DockAccessibilityService.isConnected()) 15_000L else STALE_MS)
    }

    /** 后台切应用时静默预刷新缓存，保证下次呼出 Dock 0 延迟且不二次闪烁 */
    private fun schedulePreRefresh(pkg: String) {
        if (state != State.HIDDEN) return
        // 刚刷新过（如通过 Dock 切应用后的 500ms 刷新）则跳过，避免重复执行 su
        if (RootController.cacheAgeMs() < 600L) return
        refreshAsync()
    }

    private fun barRefreshIfStale(force: Boolean) {
        if (!force) {
            val cached = RootController.cached()
            dockBar?.apps = cached
            allAppsView?.apps = AppCatalog.orderedApps(cached)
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
                ui.post {
                    refreshing.set(false)
                    val bar = dockBar
                    // 列表内容（包名 + taskId）完全一致时跳过赋值，避免无谓重绘闪烁
                    if (bar != null && !(bar.apps.size == list.size &&
                                bar.apps.indices.all { bar.apps[it].pkg == list[it].pkg && bar.apps[it].taskId == list[it].taskId })
                    ) {
                        bar.apps = list
                        Log.i(TAG, "dock data updated: ${bar.apps.size}")
                    }
                    allAppsView?.apps = AppCatalog.orderedApps(list)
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
            Log.i(TAG, "switch ${app.pkg} -> $ok")
            if (!ok) ui.post { toast("切换失败：${app.label}") }
            ui.postDelayed({ refreshAsync() }, 500)
        }
    }

    override fun onTapApp(app: RootController.RecentApp) {
        onTap(app)
    }

    override fun onDismiss() {
        if (state == State.SHOWN) {
            Log.i(TAG, "dismiss by outside/blank tap")
            hideDock()
        }
    }

    override fun onOpenSettings() {
        openSettings()
    }

    /**
     * V1.5.4：Root `am start` 主路径 + startActivity 兜底。
     * HyperOS 会拦截后台服务在 hideDock() 之后直接 startActivity，改由 uid=0 拉起设置页。
     */
    private fun openSettings() {
        Log.i("HyperDock", "openSettings triggered")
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
            Log.i("HyperDock", "openSettings root am start -> $ok")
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
            Log.e("HyperDock", "openSettings fallback failed", t)
        }
    }

    /**
     * 左圆钮：在 NORMAL ↔ ALL_APPS 之间切换。
     * 不重建窗口、不重挂窗口、不播初次呼出动画；只同步填充数据后驱动 ExpandablePanelHost 平滑扩展/收缩。
     */
    override fun onToggleAllApps() {
        if (state != State.SHOWN) return
        if (panelMode == Mode.SEARCH) return
        val host = panelHost ?: return
        if (panelMode == Mode.NORMAL) {
            val av = allAppsView ?: return
            // 先同步赋值：已加载时满图无等待
            av.apps = AppCatalog.orderedApps(RootController.cached())
            av.resetScroll()
            panelMode = Mode.ALL_APPS
            host.setExpanded(true, animate = true)
            // 仅当目录过期时才后台异步刷新并 diff 更新
            if (AppCatalog.isStale()) loadCatalogAsync()
            Log.i(TAG, "toggle all apps -> ALL_APPS (expand)")
        } else {
            panelMode = Mode.NORMAL
            host.setExpanded(false, animate = true)
            Log.i(TAG, "toggle all apps -> NORMAL (collapse)")
        }
        scheduleAutoHide(AUTO_HIDE_MS)
    }

    override fun onOpenSearch() {
        if (state != State.SHOWN) return
        Log.i(TAG, "open search panel")
        showPanel(Mode.SEARCH)
    }

    override fun onCollapseToDock() {
        if (state != State.SHOWN) return
        Log.i(TAG, "search collapse -> normal dock")
        showPanel(Mode.NORMAL)
    }

    override fun onQueryChanged(query: String, t9Mode: Boolean) {
        val sp = searchPanel ?: return
        sp.candidates = AppCatalog.search(query, t9Mode, RootController.cached())
    }

    override fun onKeyboardModeChanged(t9Mode: Boolean) {
        DockTheme.setKeyboardT9(this, t9Mode)
        Log.i(TAG, "search keyboard t9=$t9Mode")
    }

    override fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float) {
        state = State.DRAGGING
        draggedApp = app
        // 拖拽期间立刻卸掉透明背板，避免占用显存或干扰触摸流
        removeBackdrop()

        val active: View? = when (panelMode) {
            Mode.NORMAL -> dockBar
            Mode.ALL_APPS -> allAppsView
            Mode.SEARCH -> searchPanel
        }

        // 记录活动面板当前真实屏幕矩形，交给预览层做 NORMAL 态"拖回原卡片取消"判定
        val bounds = RectF()
        if (active != null) {
            val loc = IntArray(2)
            active.getLocationOnScreen(loc)
            bounds.set(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + active.width).toFloat(), (loc[1] + active.height).toFloat()
            )
        }
        // NORMAL / ALL_APPS：直接置 panelHost.alpha=0f，卡片与底栏一起隐藏且触摸流不断开
        concealInstant()
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
        attachPreview()
        val pv = preview
        if (pv != null) {
            // ALL_APPS / SEARCH 大面板态改用屏幕最底部 90~100% 横条取消
            pv.cancelStrip = panelMode != Mode.NORMAL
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
            "state -> DRAGGING mode=$panelMode app=${app.pkg} taskId=${app.taskId} rawY=$rawY " +
                    "bounds=[${bounds.left.toInt()},${bounds.top.toInt()}]-[${bounds.right.toInt()},${bounds.bottom.toInt()}] zone=${pv?.zone}"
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

        // 释放瞬间立刻让所有面板窗口离屏（alpha 已是 0，走 instant 分支无闪烁）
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
        val ok = try {
            MiniWindow.openWithRetry(app, this) { newTaskId ->
                Log.i(TAG, "taskId rebound ${app.taskId} -> $newTaskId")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "MiniWindow threw", t)
            false
        }
        Log.i(TAG, "MiniWindow result for ${app.pkg}: $ok freeform=${MiniWindow.freeformTaskIds()}")

        ui.post {
            if (ok) {
                toast("${app.label} → 原生小窗")
            } else {
                toast("${app.label} 小窗失败：任务可能已被系统回收")
            }
        }
        ui.postDelayed({ refreshAsync() }, 700)
    }

    // ---------------------------------------------------------------- 上区：原生分屏（目标在上）

    private fun doSplitUpper(app: RootController.RecentApp) {
        val fg = RootController.foregroundPackage()
        if (isHome(fg) || fg == null) {
            Log.w(TAG, "split(upper) aborted: foreground=$fg 不支持分屏")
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

        ui.post {
            if (ok) toast("已分屏：${app.label} 放入上半屏")
            else toast("分屏未生效：${app.label}")
        }
        ui.postDelayed({ refreshAsync() }, 900)
    }

    // ---------------------------------------------------------------- 下区：原应用在上、目标在下

    /**
     * 下区精准分屏的"换序组合拳"：
     * 1) 记录当前前台应用 origPkg（桌面直接拦截）；
     * 2) 先把目标应用切到前台（switchTo + waitForeground）；
     * 3) 立即调用 SplitWindow.start(origPkg)：系统把 PendingIntent 新起的 origPkg 放上半屏，
     *    当前前台的目标应用留在下半屏；
     * 4) isInSplit 后验并反馈。
     */
    private fun doSplitLower(app: RootController.RecentApp) {
        val origPkg = RootController.foregroundPackage()
        if (origPkg == null || isHome(origPkg)) {
            Log.w(TAG, "split(lower) aborted: foreground=$origPkg 不支持分屏")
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
            Log.w(TAG, "split(lower) aborted: ${app.pkg} 未到达前台")
            ui.post { toast("分屏失败：${app.label} 未能切到前台") }
            return
        }

        val ok = try {
            SplitWindow.start(this, origPkg)
        } catch (t: Throwable) {
            Log.e(TAG, "split(lower) SplitWindow threw", t)
            false
        }
        Log.i(
            TAG,
            "SplitWindow(lower orig=$origPkg target=${app.pkg}) -> $ok\n${SplitWindow.splitSnapshot()}"
        )

        ui.post {
            if (ok) toast("已分屏：${app.label} 在下半屏，原应用在上方")
            else toast("分屏未生效：${app.label}")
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
