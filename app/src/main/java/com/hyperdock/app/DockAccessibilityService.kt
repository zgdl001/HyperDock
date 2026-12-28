package com.hyperdock.app

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * 悬浮层窗口的宿主，**不做任何无障碍自动化**。
 *
 * <p>它存在的唯一理由：HyperOS 上第三方 {@code TYPE_APPLICATION_OVERLAY} 会被系统的
 * "隐藏非系统悬浮窗"机制整屏封杀。实测证据（`dumpsys window windows`）：
 *
 * <pre>
 * mPolicyVisibility=false  isVisibleByPolicy=false  isOnScreen=false
 * mIsForceHiddenNonSystemOverlayWindow=true   Surface: shown=false
 * </pre>
 *
 * <p>那个开关是进程级、且**没有引用计数**的：任意一个持有
 * {@code HIDE_NON_SYSTEM_OVERLAY_WINDOWS} 权限的前台应用调用一次
 * {@code setHideOverlayWindows(true)}，全屏所有第三方悬浮窗立刻失效；
 * 调用方即使崩溃也不会复位，于是表现成"悬浮层突然彻底看不见、而且一个触摸都收不到"
 * （本机已完整复现：Dock 的 frame 明明在 [184,2612][1255,2836]，截图里却什么都没有）。
 *
 * <p>{@code TYPE_ACCESSIBILITY_OVERLAY}（2032）不在该机制打击范围内，
 * 所以把热区、Dock、拖拽预览三类窗口全部改挂在无障碍服务上。
 * 这同时也让窗口层级更稳定 —— 无障碍层不会被普通应用窗口盖住。
 *
 * <p>代价：需要在系统设置里启用一次本服务。已提供 Root 一键写入
 * （`settings put secure enabled_accessibility_services`），见 MainActivity。
 */
class DockAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "HyperDock"

        @Volatile
        private var instance: DockAccessibilityService? = null

        /** 服务是否已真正连上（可以创建 2032 窗口） */
        @JvmStatic
        fun isConnected(): Boolean = instance != null

        @JvmStatic
        fun current(): DockAccessibilityService? = instance

        /**
         * 是否已在系统设置里勾选（不一定已连接，冷启动有几秒延迟）。
         * 用于主界面提示，不能用来判断能否挂窗口。
         */
        @JvmStatic
        fun isEnabledInSettings(context: Context): Boolean {
            val v = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (t: Throwable) {
                null
            } ?: return false
            return v.split(':').any { it.trim().startsWith(context.packageName) }
        }

        /** 我们自己的组件名，供 Root 写入 secure settings 用 */
        @JvmStatic
        fun component(context: Context): ComponentName =
            ComponentName(context, DockAccessibilityService::class.java)

        /**
         * 能创建 2032 窗口的 WindowManager，没连上就返回 null（调用方退回 2038）。
         *
         * <p>为什么不能直接用 Service 自己的 {@code getSystemService(WINDOW_SERVICE)}：
         * 那个实例没有 window token，WMS 直接回
         * {@code BadTokenException: token null is not valid; is your activity running?}（已实测）。
         * 必须用 {@code createWindowContext(TYPE_ACCESSIBILITY_OVERLAY)} 造一个带 token 的窗口上下文。
         */
        @JvmStatic
        fun overlayWindowManager(): WindowManager? = instance?.obtainOverlayWindowManager()
    }

    @Volatile
    private var overlayWm: WindowManager? = null

    /** 必须持有这个 WindowContext，否则 token 会被回收 */
    @Volatile
    private var overlayCtx: Context? = null

    private fun obtainOverlayWindowManager(): WindowManager? {
        overlayWm?.let { return it }

        // 必须用带 display 的 WindowContext 才能拿到 2032 的有效 token。
        // Android 15+ 上服务自身上下文不一定关联 display，先试无参重载，失败再显式指定默认屏幕重试。
        // 注意：失败时绝不缓存服务自身的 WindowManager（没有 window token，2032 必被拒绝，
        // 且缓存后会永久失去重试机会）。
        try {
            val ctx = try {
                createWindowContext(
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    null
                )
            } catch (t: Throwable) {
                Log.w(TAG, "createWindowContext(2032) failed: ${t.javaClass.simpleName} ${t.message}; retry with default display")
                val display = getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?: throw IllegalStateException("no default display")
                createWindowContext(
                    display,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    null
                )
            }
            val w = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (w != null) {
                overlayCtx = ctx
                overlayWm = w
                Log.i(TAG, "overlay window context ready (2032)")
                return w
            }
        } catch (t: Throwable) {
            Log.w(TAG, "overlay window context unavailable: ${t.javaClass.simpleName} ${t.message}")
        }
        return null
    }

    private fun releaseOverlayWindowManager() {
        overlayWm = null
        overlayCtx = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "a11y service connected -> overlay host ready (type 2032 available)")
        DockOverlayService.onOverlayHostChanged()
        // onServiceConnected 刚回调时 display 关联可能尚未就绪：稍后再重建一次，确保窗口挂到 2032
        Handler(Looper.getMainLooper()).postDelayed({
            if (instance === this) DockOverlayService.onOverlayHostChanged()
        }, 450L)
    }

    // 新增字段：切应用预刷新防抖
    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastEventPkg: String? = null
    private var pendingPkg: String? = null
    private val preRefreshRunnable = Runnable {
        val pkg = pendingPkg ?: return@Runnable
        DockOverlayService.onForegroundAppChanged(pkg)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // 过滤自身、系统 UI、权限弹窗、输入法等非应用切换噪声
        if (pkg == packageName ||
            pkg == "com.android.systemui" ||
            pkg == "com.android.permissioncontroller" ||
            pkg == "android" ||
            pkg.contains("inputmethod", ignoreCase = true)
        ) return
        if (pkg == lastEventPkg) return
        lastEventPkg = pkg
        pendingPkg = pkg
        // 350ms 防抖：等窗口切换动画落稳后再刷新最近任务
        uiHandler.removeCallbacks(preRefreshRunnable)
        uiHandler.postDelayed(preRefreshRunnable, 350L)
    }

    override fun onInterrupt() {
        Log.w(TAG, "a11y service interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        uiHandler.removeCallbacks(preRefreshRunnable)
        releaseOverlayWindowManager()
        Log.w(TAG, "a11y service unbound -> overlay host lost")
        DockOverlayService.onOverlayHostChanged()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        uiHandler.removeCallbacks(preRefreshRunnable)
        releaseOverlayWindowManager()
        super.onDestroy()
    }
}
