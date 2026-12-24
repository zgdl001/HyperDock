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
 * 异步圆角图标位图缓存（V1.5.5 修复滑动图标丢失问题）。
 *
 * 关键修复：
 *  - 将 inFlight 从 Set 改为包名 → 回调列表映射：后台预取（onLoaded=null）进行中时，
 *    若该图标滚入视口并附带重绘回调，会自动追加回调并在解码完成后必触发重绘，彻底解决“只显示文字占位、图标丢失”问题；
 *  - 展开期上限提升至 200 张，收起后仍裁剪回 35 张（≈2.2 MB），内存紧张裁剪至 12 张（≈0.75 MB）；
 *  - 仅在包确实不存在（NameNotFoundException）时记入 missing，偶发绘制异常不再永久拉黑；
 *  - 圆角比例对齐主界面 DockBarView（14dp / 56dp = 0.25）。
 */
object IconBitmapCache {

    private const val MAX_OPEN_ENTRIES = 200
    private const val MAX_IDLE_ENTRIES = 35
    private const val MAX_LOW_MEM_ENTRIES = 12
    private const val ICON_BMP_PX = 144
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

    /** O(1) 非阻塞读取，严禁在 UI 线程触发 PackageManager 解码。 */
    @JvmStatic
    fun get(pkg: String): Bitmap? = cache.get(pkg)

    /** 异步加载并预烘焙圆角 Bitmap；若同包正在预取中，自动补挂 UI 刷新回调。 */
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
                    // 回退直接从 PackageManager 重新读取一次，避免复用已 mutate 的 Drawable 出错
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

    /** 后台预热前 N 个应用图标（默认 35 = 全部应用首屏 7 行），消除切入时的图标闪现。 */
    @JvmStatic
    fun prewarm(context: Context, pkgs: List<String>, limit: Int = MAX_IDLE_ENTRIES) {
        val count = pkgs.size.coerceAtMost(limit)
        for (i in 0 until count) {
            request(context, pkgs[i], null, null)
        }
    }

    /** 悬浮层收起时调用：保留首屏 35 张（≈2.2MB），释放滚动期间多加载的图标。 */
    @JvmStatic
    fun onDockHidden() {
        cache.trimToSize(MAX_IDLE_ENTRIES)
    }

    /** 系统内存紧张时调用：压缩到 12 张（≈0.75MB）。 */
    @JvmStatic
    fun onTrimMemory() {
        cache.trimToSize(MAX_LOW_MEM_ENTRIES)
    }

    /** 应用列表重新扫描时清空缺失标记，允许新安装/更新的应用重新加载图标。 */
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
