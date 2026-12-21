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
 * 悬浮层主服务（V1.3 · 内置底角手势默认开启 + 零唤醒轮询）。
 *
 * <p>状态机：{@code HIDDEN → SHOWN → DRAGGING → HIDDEN}。
 *
 * <p>V1.2 的关键变化：
 * <ul>
 *   <li>内置底角手势 hd_touchd 默认关闭（设置页可手动开）；关闭时服务启动/停止都会彻底清理
 *       hd_touchd 进程，释放 EVIOCGRAB，不再有后台触摸转发耗电；</li>
 *   <li>Dock 显示期间按需挂载一层全屏透明点击背板（Backdrop，2032 宿主，FLAG_NOT_FOCUSABLE），
 *       点空白即收起；隐藏或开始拖拽时立即 removeViewImmediate 卸载，不在平时占用显存；</li>
 *   <li>Dock 取消展开条/横滑，按项数动态 1~3 行 + 仅纵向滚动；长按图标统一进入拖拽；</li>
 *   <li>拖拽落点：原 Dock 矩形内 = 取消；上区 = 目标进上半屏；中区 = 原生小窗；
 *       下区 = 原应用留上半屏、目标放下半屏。</li>
 * </ul>
 */
class DockOverlayService : Service(), DockBarView.Listener {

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

        private const val DOCK_SHOWN_Y_DP = 84
        private const val DOCK_HIDDEN_Y_DP = -400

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
    }

    private enum class State { HIDDEN, SHOWN, DRAGGING }

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var io: ExecutorService? = null

    /** 真正用来挂窗口的 WindowManager（2032 无障碍宿主优先，退回服务自身 2038） */
    private var activeWm: WindowManager? = null

    private fun win(): WindowManager = activeWm ?: wm

    private var touchDaemon: TouchDaemon? = null
    private var dockBar: DockBarView? = null
    private var dockAttached = false
    private var preview: DragPreviewView? = null
    private var backdrop: View? = null

    @Volatile
    private var state = State.HIDDEN
    private var dockLp: WindowManager.LayoutParams? = null

    /** 本次显示周期由谁负责「点空白收起」：true=hd_touchd GUARD，false=透明点击背板（二选一） */
    private var showUseGuard = false

    /** Dock 窗口此刻是否在屏幕内（与拖拽期间 alpha=0 但窗口保留在屏内区分） */
    private var windowOnScreen = false

    private var draggedApp: RootController.RecentApp? = null

    private val refreshing = AtomicBoolean(false)
    private var animator: ValueAnimator? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        io = Executors.newSingleThreadExecutor { r -> Thread(r, "hyperdock-io") }
        // 恢复设置页开关（默认关闭内置底角手势）
        touchDaemonEnabled = SettingsActivity.touchDaemonEnabled(this)
        // 预热：先把最近任务缓存填好，第一次呼出不用等 su
        io?.execute { warmUp() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        runningFlag = true
        hostListener = this
        if (dockBar == null) ui.post { attachAll() }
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
        if (state != State.HIDDEN) hideDock()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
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
        Log.i(TAG, "attachAll with wm=${if (activeWm === wm) "app" else "a11y-overlay"}")
        startTouchDaemon()
        if (dockBar == null) attachDock()
        // Dock / DragPreviewView / 透明点击背板均按需挂载、用完立即卸载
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

    /**
     * 内置底角触发 —— EVIOCGRAB + uinput 原生守护进程（默认关闭，可手动开启）。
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

    private fun attachDock() {
        if (dockBar != null) return

        val bar = DockBarView(this)
        bar.listener = this
        bar.alpha = 0f
        dockBar = bar

        // 不用 FLAG_WATCH_OUTSIDE_TOUCH：实测它会吞掉同屏其它触摸。
        // 收起由：点空白背板 / 点图标 / 拖拽取消 / 空闲超时 保证。
        val lp = lpOf(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        )
        lp.y = dp(DOCK_HIDDEN_Y_DP)
        dockLp = lp
        bar.apps = RootController.cached()
    }

    /** 从 WindowManager 摘除 Dock（隐藏后不在系统里常驻任何悬浮窗口） */
    private fun detachDockWindow(bar: DockBarView) {
        if (!dockAttached) return
        dockAttached = false
        try {
            win().removeViewImmediate(bar)
        } catch (t: Throwable) {
            Log.w(TAG, "remove dock failed: ${t.javaClass.simpleName}")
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

        val bar = dockBar
        if (bar != null) detachDockWindow(bar)
        val pv = preview
        preview = null
        if (pv != null) {
            try {
                win().removeViewImmediate(pv)
            } catch (t: Throwable) {
                Log.w(TAG, "remove drag-preview failed: ${t.javaClass.simpleName}")
            }
        }
        dockBar = null
        dockLp = null
        showUseGuard = false
        windowOnScreen = false
        state = State.HIDDEN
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

    /** 点 Dock 之外的空白：收起（仅内置手势开启时由 GUARD 触发；默认由背板负责）。 */
    private fun onOutsideTap() {
        if (state == State.SHOWN) {
            Log.i(TAG, "dismiss by blank tap (guard)")
            hideDock()
        }
    }

    /**
     * 把 Dock 当前屏幕矩形交给内置触摸监视器（仅在 hd_touchd 开启时有效），供 GUARD 兜底。
     */
    private fun syncDockGuard() {
        val tm = touchDaemon ?: return
        val bar = dockBar
        if (!guardActive() || bar == null || !windowOnScreen || state == State.DRAGGING) {
            tm.sendGuard(false, 0f, 0f, 0f, 0f)
            return
        }
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        val w = bar.width
        val h = bar.height
        val onScreen = loc[1] < screenHeight() - 1
        if (!onScreen || w <= 0 || h <= 0) {
            tm.sendGuard(false, 0f, 0f, 0f, 0f)
            return
        }

        val wScreen = screenWidth()
        val lpBottom = screenHeight() - dp(DOCK_SHOWN_Y_DP)
        val left = minOf(loc[0], (wScreen - w) / 2)
        val right = maxOf(loc[0] + w, (wScreen + w) / 2)
        val top = minOf(loc[1], lpBottom - h)
        val bottom = maxOf(loc[1] + h, lpBottom)

        tm.sendGuard(true, left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        Log.i(TAG, "dock guard [$left,$top]-[$right,$bottom]")
    }

    /** 本次呼出是否走原生 GUARD（hd_touchd 在跑）：是则不再叠加全屏点击背板 */
    private fun guardActive(): Boolean = showUseGuard

    /**
     * 显示 Dock：
     * - hd_touchd 未运行时挂透明点击背板（2032）承接「点空白收起」，再把 Dock 挂在其上；
     * - hd_touchd 运行时由 GUARD 负责空白点击，不挂背板，两种机制严格二选一，不会触发两次 hideDock。
     * 窗口都只在 SHOWN/DRAGGING 期间存在，隐藏后系统里不常驻任何悬浮窗口。
     */
    private fun showDock() {
        if (dockBar == null) attachDock()
        val bar = dockBar ?: return
        val lp = dockLp ?: return

        bar.resetScroll()
        lp.y = dp(DOCK_SHOWN_Y_DP)
        showUseGuard = touchDaemon?.isRunning() == true

        if (!showUseGuard && backdrop == null) {
            // 极端情况（拖拽中收到外部 toggle）：先把可能还在的 Dock 摘掉，保证背板在下、Dock 在上
            if (dockAttached) detachDockWindow(bar)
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

        if (!dockAttached) {
            bar.alpha = 0f
            bar.translationY = dp(18).toFloat()
            addWindow("dock", bar, lp)
            dockAttached = true
        } else {
            try {
                win().updateViewLayout(bar, lp)
            } catch (t: Throwable) {
                Log.w(TAG, "updateViewLayout(shown) failed: ${t.javaClass.simpleName}")
            }
        }

        windowOnScreen = true
        animateIn(bar)
        state = State.SHOWN
        Log.i(TAG, "state -> SHOWN (backdrop=${backdrop != null}, guard=${guardActive()})")

        syncDockGuard()
        ui.postDelayed({ syncDockGuard() }, 210L)

        scheduleAutoHide(AUTO_HIDE_MS)
        ensureFreshData()
    }

    private fun animateIn(bar: DockBarView) {
        animator?.cancel()
        bar.translationY = dp(18).toFloat()
        bar.alpha = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                bar.alpha = f
                bar.translationY = dp(18) * (1f - f)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || state != State.SHOWN) return
                    bar.alpha = 1f
                    bar.translationY = 0f
                    syncDockGuard()
                }
            })
            start()
        }
    }

    /** 完整收起：先立即卸背板，动画结束后把窗口挪到屏幕外。 */
    private fun hideDock() {
        removeBackdrop()
        val bar = dockBar ?: return
        val lp = dockLp ?: return
        if (!windowOnScreen && state == State.HIDDEN) return

        scheduleAutoHide(0L)
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
        animator?.cancel()
        state = State.HIDDEN

        // 拖拽刚结束（Dock 已被 concealInstant 置 alpha=0）：不再播放淡出，直接移出屏幕，
        // 避免从 alpha 0 跳回 1 造成闪一下。
        if (bar.alpha <= 0.01f) {
            animator = null
            bar.alpha = 0f
            bar.translationY = 0f
            bar.resetScroll()
            lp.y = dp(DOCK_HIDDEN_Y_DP)
            detachDockWindow(bar)
            windowOnScreen = false
            Log.i(TAG, "state -> HIDDEN (instant)")
            return
        }

        animator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 130L
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                bar.alpha = f
                bar.translationY = dp(18) * (1f - f)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || state != State.HIDDEN) return
                    bar.alpha = 0f
                    bar.translationY = 0f
                    bar.resetScroll()
                    lp.y = dp(DOCK_HIDDEN_Y_DP)
                    detachDockWindow(bar)
                    windowOnScreen = false
                }
            })
            start()
        }
        Log.i(TAG, "state -> HIDDEN")
    }

    /**
     * 只把内容抹掉、窗口留在原位 —— 拖拽期间必须用这个。
     */
    private fun concealInstant() {
        val bar = dockBar ?: return
        animator?.cancel()
        bar.alpha = 0f
        bar.translationY = 0f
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
            dockBar?.apps = RootController.cached()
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
                    val bar = dockBar ?: return@post
                    // 列表内容（包名 + taskId）完全一致时跳过赋值，避免无谓重绘闪烁
                    if (bar.apps.size == list.size &&
                        bar.apps.indices.all { bar.apps[it].pkg == list[it].pkg && bar.apps[it].taskId == list[it].taskId }
                    ) {
                        return@post
                    }
                    bar.apps = list
                    Log.i(TAG, "dock data updated: ${bar.apps.size}")
                }
            } catch (t: Throwable) {
                refreshing.set(false)
                Log.e(TAG, "refreshAsync failed", t)
            }
        }
    }

    // ---------------------------------------------------------------- Dock 回调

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

    override fun onDismiss() {
        if (state == State.SHOWN) {
            Log.i(TAG, "dismiss by outside/blank tap")
            hideDock()
        }
    }

    override fun onOpenSettings() {
        Log.i(TAG, "gear tapped -> open settings")
        hideDock()
        try {
            startActivity(
                Intent(this, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "open settings failed: ${t.javaClass.simpleName}")
        }
    }

    override fun onDragStart(app: RootController.RecentApp, rawX: Float, rawY: Float) {
        state = State.DRAGGING
        draggedApp = app
        // 拖拽期间立刻卸掉透明背板，避免占用显存或干扰触摸流
        removeBackdrop()

        // 记录 Dock 卡片当前真实屏幕矩形，交给预览层做"拖回 Dock 取消"判定
        val bounds = RectF()
        val bar = dockBar
        if (bar != null) {
            val loc = IntArray(2)
            bar.getLocationOnScreen(loc)
            bounds.set(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + bar.width).toFloat(), (loc[1] + bar.height).toFloat()
            )
        }
        concealInstant()
        touchDaemon?.sendGuard(false, 0f, 0f, 0f, 0f)
        attachPreview()
        val pv = preview
        if (pv != null) {
            pv.dockBounds = bounds
            pv.dragIcon = app.icon
            pv.dragLabel = app.label
            pv.fingerX = rawX
            pv.fingerY = rawY
            pv.zone = pv.zoneAt(rawX, rawY)
            pv.alpha = 1f
        }
        Log.i(
            TAG,
            "state -> DRAGGING app=${app.pkg} taskId=${app.taskId} rawY=$rawY " +
                    "dock=[${bounds.left.toInt()},${bounds.top.toInt()}]-[${bounds.right.toInt()},${bounds.bottom.toInt()}] zone=${pv?.zone}"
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

        // 释放瞬间立刻让 Dock 窗口离屏（alpha 已是 0，走 instant 分支无闪烁）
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
