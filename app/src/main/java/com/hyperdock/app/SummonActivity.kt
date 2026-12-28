package com.hyperdock.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * 外部唤起入口：透明、无动画、不占最近任务、不抢底层焦点。
 *
 * <p>它是默认的 MAIN/LAUNCHER 桌面图标入口，也是 EdgeX 等第三方手势软件的目标 Activity。
 * <ul>
 *   <li>服务已在运行 → 立即发 ACTION_TOGGLE_DOCK（未显示则弹、已显示则收），finish() 不留界面；</li>
 *   <li>服务未运行但具备 Root + 悬浮窗权限 → 直接 startForegroundService 拉起轻量服务并弹 Dock，
 *       不再每次都强跳设置页；</li>
 *   <li>仅缺 Root / 悬浮窗权限时才跳 [SettingsActivity] 引导。</li>
 * </ul>
 */
class SummonActivity : Activity() {

    companion object {
        const val TAG = "HyperDock"

        /** 公开 Action：Tasker / 快捷方式 / 第三方手势软件可直接发这个意图弹 Dock */
        const val ACTION_SUMMON = "com.hyperdock.app.ACTION_SUMMON"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // V1.6：锁屏 / 息屏期间彻底禁止呼出（不派发 toggle、不拉起服务）
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (keyguard?.isKeyguardLocked == true || power?.isInteractive == false) {
            Log.i(TAG, "summon ignored: keyguard=${keyguard?.isKeyguardLocked} interactive=${power?.isInteractive}")
            finish()
            return
        }

        // 服务已在运行：主线程直接派发 toggle（不碰 su，极速路径）
        if (DockOverlayService.isRunning()) {
            Log.i(TAG, "summon: service running, toggle dock (fast path)")
            try {
                startService(
                    Intent(this, DockOverlayService::class.java)
                        .setAction(DockOverlayService.ACTION_TOGGLE_DOCK)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "summon: toggle failed ${t.javaClass.simpleName}")
            }
            finish()
            overridePendingTransition(0, 0)
            return
        }

        // 服务未运行：后台检查权限，具备条件则直接拉起服务并弹出 Dock
        Thread({
            val root = try {
                RootShell.hasRoot()
            } catch (t: Throwable) {
                false
            }
            val overlay = Settings.canDrawOverlays(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!root || !overlay) {
                    Log.i(TAG, "summon: missing root=$root overlay=$overlay -> settings")
                    startActivity(Intent(this, SettingsActivity::class.java))
                    finish()
                } else {
                    Log.i(TAG, "summon: service not running, startForegroundService + toggle")
                    try {
                        startForegroundService(
                            Intent(this, DockOverlayService::class.java)
                                .setAction(DockOverlayService.ACTION_TOGGLE_DOCK)
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "summon: start service failed ${t.javaClass.simpleName}")
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    finish()
                }
            }
        }, "hyperdock-summon").start()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }
}
