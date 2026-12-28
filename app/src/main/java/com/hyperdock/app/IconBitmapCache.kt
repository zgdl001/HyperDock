package com.hyperdock.app

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 异步圆角图标位图缓存（V1.6 内存均衡版）：
 *  - 单张 128×128 ARGB_8888 ≈ 64 KB（对齐 56dp/14dp 圆角比例，兼顾清晰度与内存占用）；
 *  - 展开滑动期上限 140 张（≈ 8.8 MB），彻底杜绝缓存淘汰抖动与丢图标；
 *  - 收起休眠立即裁回 35 张（≈ 2.2 MB），保证下次秒出不闪；
 *  - 系统低内存裁剪至 12 张（≈ 0.75 MB）；后台 2 线程空闲 15 秒自动回收，待机 0% CPU。
 */
object IconBitmapCache {

    private const val MAX_OPEN_ENTRIES = 140
    private const val MAX_IDLE_ENTRIES = 35
    private const val MAX_LOW_MEM_ENTRIES = 12
    private const val ICON_BMP_PX = 128
    private const val CORNER_RATIO = 14f / 56f

    private val cache = LruCache<String, Bitmap>(MAX_OPEN_ENTRIES)
    private val lock = Any()
    private val inFlight = HashMap<String, MutableList<() -> Unit>>()
    private val missing = Collections.synchronizedSet(HashSet<String>())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val executor = ThreadPoolExecutor(
        2, 2,
        15L, TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { r ->
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Throwable) {
            }
            r.run()
        }, "hd-icon-loader").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    @JvmStatic
    fun get(pkg: String): Bitmap? = cache.get(pkg)

    @JvmStatic
    fun request(
        context: Context,
        pkg: String,
        existingDrawable: Drawable? = null,
        onLoaded: (() -> Unit)? = null
    ) {
        if (cache.get(pkg) != null) {
            if (onLoaded != null) mainHandler.post(onLoaded)
            return
        }
        if (missing.contains(pkg)) return

        val shouldStart: Boolean
        synchronized(lock) {
            if (cache.get(pkg) != null) {
                if (onLoaded != null) mainHandler.post(onLoaded)
                return
            }
            val list = inFlight[pkg]
            if (list != null) {
                if (onLoaded != null && !list.contains(onLoaded)) {
                    list.add(onLoaded)
                }
                shouldStart = false
            } else {
                val created = ArrayList<() -> Unit>(2)
                if (onLoaded != null) created.add(onLoaded)
                inFlight[pkg] = created
                shouldStart = true
            }
        }
        if (!shouldStart) return

        val appCtx = context.applicationContext
        try {
            executor.execute {
                var bmp: Bitmap? = null
                var notFound = false
                try {
                    val cloned = try {
                        existingDrawable?.constantState?.newDrawable(appCtx.resources)
                    } catch (_: Throwable) {
                        null
                    }
                    val drawable = cloned ?: appCtx.packageManager.getApplicationIcon(pkg)
                    bmp = renderRoundedBitmap(drawable)
                } catch (_: PackageManager.NameNotFoundException) {
                    notFound = true
                } catch (_: Throwable) {
                    try {
                        val fresh = appCtx.packageManager.getApplicationIcon(pkg)
                        bmp = renderRoundedBitmap(fresh)
                    } catch (_: PackageManager.NameNotFoundException) {
                        notFound = true
                    } catch (_: Throwable) {
                        bmp = null
                    }
                }

                val callbacks: List<() -> Unit>
                synchronized(lock) {
                    if (bmp != null) {
                        cache.put(pkg, bmp)
                    } else if (notFound) {
                        missing.add(pkg)
                    }
                    callbacks = inFlight.remove(pkg) ?: emptyList()
                }

                if (bmp != null && callbacks.isNotEmpty()) {
                    mainHandler.post {
                        for (cb in callbacks) {
                            cb.invoke()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            synchronized(lock) { inFlight.remove(pkg) }
        }
    }

    @JvmStatic
    fun prewarm(context: Context, pkgs: List<String>, limit: Int = MAX_IDLE_ENTRIES) {
        val count = pkgs.size.coerceAtMost(limit)
        for (i in 0 until count) {
            request(context, pkgs[i], null, null)
        }
    }

    @JvmStatic
    fun onDockHidden() {
        cache.trimToSize(MAX_IDLE_ENTRIES)
    }

    @JvmStatic
    fun onTrimMemory() {
        cache.trimToSize(MAX_LOW_MEM_ENTRIES)
    }

    @JvmStatic
    fun clearMissing() {
        missing.clear()
    }

    private fun renderRoundedBitmap(drawable: Drawable): Bitmap {
        val size = ICON_BMP_PX
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val r = size * CORNER_RATIO
        val path = Path().apply {
            addRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), r, r, Path.Direction.CW)
        }
        canvas.clipPath(path)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bmp
    }
}
