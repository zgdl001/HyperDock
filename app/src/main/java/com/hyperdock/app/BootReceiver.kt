package com.hyperdock.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * 开机自启：BOOT_COMPLETED 后拉起轻量前台服务（DockOverlayService）。
 * 不启动 hd_touchd；是否启用内置底角手势仍由设置页开关决定。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            if (!Settings.canDrawOverlays(context)) {
                Log.i("HyperDock", "boot: skip, overlay permission missing")
                return
            }
            context.startForegroundService(Intent(context, DockOverlayService::class.java))
            Log.i("HyperDock", "boot: DockOverlayService start requested")
        } catch (t: Throwable) {
            Log.w("HyperDock", "boot: start failed ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
