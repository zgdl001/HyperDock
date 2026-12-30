package com.hyperdock.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.util.Log
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.icu.text.Transliterator
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Independent, opt-in actions. Never masquerade as an app/task or use root to bypass export checks. */
object QuickShortcuts {
    private const val PREFS = "hyperdock_quick_shortcuts"
    private const val KEY_SELECTED = "selected"
    private const val PREFIX = "quick:"
    private const val NS = "http://schemas.android.com/apk/res/android"
    private const val META = "android.app.shortcuts"
    private const val TTL = 5 * 60 * 1000L
    private val common = linkedMapOf(
        "com.tencent.mm" to "微信",
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.sankuai.meituan" to "美团"
    )
    private const val WECHAT = "com.tencent.mm"
    private const val ALIPAY = "com.eg.android.AlipayGphone"
    private const val MEITUAN = "com.sankuai.meituan"
    private data class Action(val pkg: String, val kind: String, val title: String) {
        val id get() = "$PREFIX$kind:$pkg"
    }
    private val actions = listOf(
        Action(WECHAT, "scan", "扫一扫"), Action(WECHAT, "pay", "付款码"), Action(WECHAT, "collect", "收款码"),
        Action(ALIPAY, "scan", "扫一扫"), Action(ALIPAY, "pay", "付款码"), Action(ALIPAY, "collect", "收款码"),
        Action(MEITUAN, "scan", "扫一扫")
    )
    // Existing selections remain unchanged; new payment/collection entries are opt-in.
    private val defaultIds = actions.filter { it.kind == "scan" }.map { it.id }.toSet()
    private val actionIds = actions.map { it.id }
    private fun actionFor(pkg: String, title: String): Action? {
        val t = title.trim().lowercase(Locale.ROOT).replace(" ", "")
            .removePrefix(common[pkg].orEmpty().lowercase(Locale.ROOT))
        val kind = when (t) {
            "扫一扫", "扫码", "扫描二维码", "scan", "scanqrcode" -> "scan"
            "付款码", "付款", "收付款", "收付款码", "支付码", "paycode", "paymentcode" -> "pay"
            "收款码", "收款", "二维码收款", "receivecode", "collectioncode" -> "collect"
            else -> return null
        }
        return actions.firstOrNull { it.pkg == pkg && it.kind == kind }
    }

    data class Entry(
        val id: String,
        val pkg: String,
        val label: String,
        val dockLabel: String,
        val component: ComponentName,
        val icon: Drawable?,
        val intents: List<Intent> = emptyList(),
        val platformId: String? = null,
        val compatibility: Boolean = false,
        val searchKeys: List<String> = emptyList(),
        val legacyIds: Set<String> = emptySet(),
        val manualCollect: Boolean = false
    )

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var refreshedAt = 0L
    private val refreshRunning = AtomicBoolean(false)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun enabledIds(ctx: Context): Set<String> =
        runCatching { prefs(ctx).getStringSet(KEY_SELECTED, defaultIds)?.toSet() }
            .getOrNull() ?: defaultIds

    fun all(): List<Entry> = entries
    private fun selected(id: String, ids: Set<String>, catalog: List<Entry>) =
        id in ids || catalog.firstOrNull { it.id == id }?.legacyIds?.any { it in ids } == true
    fun isSelected(ctx: Context, id: String) = selected(id, enabledIds(ctx), entries)
    fun setSelected(ctx: Context, id: String, enabled: Boolean): Boolean {
        val next = enabledIds(ctx).toMutableSet()
        entries.firstOrNull { it.id == id }?.legacyIds?.let { next.removeAll(it) }
        if (enabled) next.add(id) else next.remove(id)
        return runCatching { prefs(ctx).edit().putStringSet(KEY_SELECTED, next).apply() }
            .onFailure { Log.e("HyperDock", "save shortcut selection failed", it) }.isSuccess
    }

    fun isShortcut(app: RootController.RecentApp) = app.pkg.startsWith(PREFIX)

    /** Never use the Dock app-switch I/O queue for APK scans. Only one temporary worker
     * runs when the cache expires. The current panel keeps its snapshot until its normal refresh. */
    fun refreshAsync(ctx: Context, force: Boolean = false, onComplete: (() -> Unit)? = null) {
        if (!force && refreshedAt != 0L && System.currentTimeMillis() - refreshedAt < TTL) return
        if (!refreshRunning.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        Thread({
            try {
                refreshIfNeeded(appCtx, force)
                onComplete?.invoke()
            } catch (e: Throwable) {
                Log.w("HyperDock", "shortcut catalog refresh failed", e)
            } finally {
                refreshRunning.set(false)
            }
        }, "hd-shortcut-refresh").apply { isDaemon = true; start() }
    }

    /** Call from background only. Settings forces refresh; opening the Dock never scans APKs. */
    @Synchronized
    fun refreshIfNeeded(ctx: Context, force: Boolean = false) {
        if (!force && System.currentTimeMillis() - refreshedAt < TTL && refreshedAt != 0L) return
        val pm = ctx.packageManager
        val found = LinkedHashMap<String, Entry>()
        val translit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { Transliterator.getInstance("Han-Latin; Latin-ASCII") }.getOrNull()
        } else null
        val launcher = ctx.getSystemService(LauncherApps::class.java)
        val host = runCatching { launcher?.hasShortcutHostPermission() == true }.getOrDefault(false)
        val apps = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList()).filter { it.activityInfo.packageName != ctx.packageName }

        fun put(pkg: String, sourceId: String, appName: String, title: String,
                component: ComponentName, baseIcon: Drawable?, intents: List<Intent> = emptyList(),
                platformId: String? = null, compatibility: Boolean = false, nativeIcon: Boolean = false) {
            val action = actionFor(pkg, title)
            val originalId = "$PREFIX$sourceId"
            val id = action?.id ?: originalId
            val legacy = if (id != originalId) setOf(originalId) else emptySet()
            val existing = found[id]
            if (existing != null) {
                found[id] = existing.copy(legacyIds = existing.legacyIds + legacy)
                return
            }
            val label = if (action != null) "${common[pkg]}${action.title}" else "$appName · $title"
            val dockLabel = if (action != null) label else title
            val keys = makeSearchKeys("$label $dockLabel $appName $title", translit)
            val appIcon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
            val icon = baseIcon ?: appIcon
            val rendered = icon?.let {
                renderIcon(ctx, it,
                    action = if (!nativeIcon) action?.kind else null,
                    publisherBadge = if (nativeIcon) appIcon else null, publisherPackage = pkg)
            }
            found[id] = Entry(id, pkg, label, dockLabel, component,
                rendered, intents, platformId, compatibility, keys, legacy)
        }

        if (host && launcher != null) {
            val shortcuts = runCatching {
                launcher.getShortcuts(LauncherApps.ShortcutQuery().setQueryFlags(
                    LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
                ), Process.myUserHandle()).orEmpty()
            }.getOrDefault(emptyList())
            for (s in shortcuts) {
                if (s.`package` == ctx.packageName || !s.isEnabled) continue
                val ri = apps.firstOrNull { it.activityInfo.packageName == s.`package` } ?: continue
                val component = s.activity ?: ComponentName(s.`package`, ri.activityInfo.name)
                val name = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(s.`package`)
                val title = s.shortLabel?.toString()?.takeIf { it.isNotBlank() } ?: continue
                val shortcutIcon = runCatching { launcher.getShortcutIconDrawable(s, 0) }.getOrNull()
                put(s.`package`, "app:${s.`package`}:${s.id}", name, title, component, shortcutIcon,
                    platformId = s.id, nativeIcon = shortcutIcon != null)
            }
        }

        // Static shortcut XML is app-published metadata. Only routes accessible to ordinary
        // apps are included. No private activities, permission bypass, or launcher takeover.
        for (ri in apps) {
            val ai = ri.activityInfo
            if (ai.metaData?.containsKey(META) != true) continue
            val pkg = ai.packageName
            val res = runCatching { pm.getResourcesForApplication(ai.applicationInfo) }.getOrNull() ?: continue
            val parser = runCatching { ai.loadXmlMetaData(pm, META) }.getOrNull() ?: continue
            try {
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "shortcut") {
                        val depth = parser.depth
                        val sid = parser.getAttributeValue(NS, "shortcutId").orEmpty()
                        val title = attrText(res, parser.getAttributeResourceValue(NS, "shortcutShortLabel", 0),
                            parser.getAttributeValue(NS, "shortcutShortLabel"))
                        val enabled = parser.getAttributeBooleanValue(NS, "enabled", true)
                        val iconId = parser.getAttributeResourceValue(NS, "icon", 0)
                        val intents = ArrayList<Intent>()
                        while (true) {
                            val next = parser.next()
                            if (next == XmlPullParser.END_DOCUMENT ||
                                (next == XmlPullParser.END_TAG && parser.depth == depth)) break
                            if (next == XmlPullParser.START_TAG && parser.name == "intent" && parser.depth == depth + 1) {
                                intents.add(Intent.parseIntent(res, parser, Xml.asAttributeSet(parser)))
                            }
                        }
                        if (enabled && sid.isNotBlank() && title.isNotBlank() && intents.isNotEmpty()) {
                            val safe = intents.mapNotNull { safeIntent(ctx, pkg, it) }
                            if (safe.size == intents.size) {
                                val icon = if (iconId != 0) runCatching { res.getDrawable(iconId, null) }.getOrNull() else null
                                put(pkg, "app:$pkg:$sid", ri.loadLabel(pm).toString(), title,
                                    ComponentName(pkg, ai.name), icon, safe, nativeIcon = icon != null)
                            }
                        }
                    }
                    event = parser.next()
                }
            } catch (_: Exception) {
                // Malformed/unsupported app resources cannot affect other apps or normal Dock entries.
            } finally {
                parser.close()
            }
        }

        // Only app-published shortcuts and same-publisher exported routes are allowed.
        // Resolution is not proof of in-app navigation. These candidates need handset tests.
        fun view(uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        fun component(pkg: String, klass: String) =
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName(pkg, klass))
        // The installed WeChat publishes these two system shortcut actions. Its dispatcher is
        // exported, and both actions use a fixed, non-account-specific LaunchType.
        fun wechatShortcut(type: String) = Intent("com.tencent.mm.ui.ShortCutDispatchAction")
            .setComponent(ComponentName(WECHAT, "com.tencent.mm.ui.ShortCutDispatchActivity"))
            .putExtra("LauncherUI.Shortcut.LaunchType", type)
        val routes = mapOf(
            "scan:$WECHAT" to listOf(wechatShortcut("launch_type_scan_qrcode"),
                component(WECHAT, "com.tencent.mm.ui.LauncherUI")
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .putExtra("LauncherUI.From.Scaner.Shortcut", true)),
            "pay:$WECHAT" to listOf(wechatShortcut("launch_type_offline_wallet"),
                component(WECHAT, "com.tencent.mm.plugin.offline.ui.WalletOfflineCoinPurseUI")),
            "collect:$WECHAT" to listOf(
                component(WECHAT, "com.tencent.mm.plugin.collect.ui.CollectMainUI")),
            "scan:$ALIPAY" to listOf(view("alipayqr://platformapi/startapp?saId=10000007")),
            "pay:$ALIPAY" to listOf(view("alipayqr://platformapi/startapp?appId=20000056"),
                view("alipay://platformapi/startapp?appId=20000056")),
            "collect:$ALIPAY" to listOf(view("alipayqr://platformapi/startapp?saId=20000123"),
                view("alipay://platformapi/startapp?appId=20000123")),
            "scan:$MEITUAN" to listOf(view("imeituan://www.meituan.com/scanQRCode"))
        )
        // Meituan's published scan shortcut includes its launcher/home Activity first.
        // Its exported scanQRCode URI is the same action without that intentional home hop.
        val meituanScan = "${PREFIX}scan:$MEITUAN"
        val meituanDirect = routes["scan:$MEITUAN"].orEmpty().firstNotNullOfOrNull { safeIntent(ctx, MEITUAN, it) }
        val meituanPublished = found[meituanScan]
        if (meituanPublished != null && meituanDirect != null) {
            found[meituanScan] = meituanPublished.copy(intents = listOf(meituanDirect), platformId = null)
        }
        for (action in actions) {
            if (action.id in found) continue
            val pkg = action.pkg
            val ri = apps.firstOrNull { it.activityInfo.packageName == pkg } ?: continue
            val safe = routes["${action.kind}:$pkg"].orEmpty().firstNotNullOfOrNull { safeIntent(ctx, pkg, it) }
            if (safe != null) {
                put(pkg, "${action.kind}:$pkg", common.getValue(pkg), action.title,
                    ComponentName(pkg, ri.activityInfo.name),
                    runCatching { ri.loadIcon(pm) }.getOrNull(), listOf(safe), compatibility = true)
            } else if (pkg == WECHAT && action.kind == "collect") {
                // WeChat may not expose CollectMainUI. Never bypass its access restrictions.
                // If a pay/receive entry is available, offer it with an explicit manual-next-step label.
                val pay = found["${PREFIX}pay:$WECHAT"] ?: continue
                val label = "微信收款码（需在收付款中选择）"
                val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
                found[action.id] = pay.copy(id = action.id, label = label, dockLabel = label,
                    icon = icon?.let { renderIcon(ctx, it, "collect", publisherPackage = WECHAT) }, compatibility = true,
                    searchKeys = makeSearchKeys(label, translit), legacyIds = emptySet(), manualCollect = true)
            }
        }

        entries = found.values.sortedWith(compareBy<Entry> {
            actionIds.indexOf(it.id).let { i -> if (i >= 0) i else actionIds.size }
        }.thenBy { it.label })
        refreshedAt = System.currentTimeMillis()
    }

    private fun attrText(res: Resources, id: Int, value: String?): String =
        if (id != 0) runCatching { res.getText(id).toString() }.getOrDefault("")
        else value.orEmpty().takeUnless { it.startsWith("@") }.orEmpty()

    /** Explicit, same-publisher target, ordinary Android access checks, no delegated URI grants. */
    private fun safeIntent(ctx: Context, pkg: String, source: Intent): Intent? {
        return runCatching {
            if (source.selector != null || source.clipData != null || source.component?.packageName?.let { it != pkg } == true ||
                source.`package`?.let { it != pkg } == true) return null
            val intent = Intent(source).setPackage(pkg)
            val ai = intent.resolveActivityInfo(ctx.packageManager, 0) ?: return null
            if (ai.packageName != pkg || !ai.exported || !ai.enabled || !ai.applicationInfo.enabled) return null
            if (ai.permission != null && ctx.checkSelfPermission(ai.permission) != PackageManager.PERMISSION_GRANTED) return null
            intent.flags = 0
            intent.component = ComponentName(ai.packageName, ai.name)
            intent
        }.getOrNull()
    }

    /** Draw an icon into a uniform optical frame, not a uniform file bounding box.
     * Rasterize first so adaptive masks and transparent internal padding are respected. */
    private fun drawNormalized(ctx: Context, canvas: Canvas, source: Drawable, target: android.graphics.RectF): Boolean {
        val side = 192
        val sample = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val drawable = source.constantState?.newDrawable(ctx.resources)?.mutate() ?: source
        val old = android.graphics.Rect(drawable.bounds)
        try {
            val iw = drawable.intrinsicWidth.coerceAtLeast(1)
            val ih = drawable.intrinsicHeight.coerceAtLeast(1)
            val factor = minOf(side.toFloat() / iw, side.toFloat() / ih)
            val w = (iw * factor).toInt().coerceIn(1, side)
            val h = (ih * factor).toInt().coerceIn(1, side)
            val x = (side - w) / 2
            val y = (side - h) / 2
            drawable.setBounds(x, y, x + w, y + h)
            drawable.draw(Canvas(sample))
            val pixels = IntArray(side * side)
            sample.getPixels(pixels, 0, side, 0, 0, side, side)
            val visible = visibleBounds(pixels, side, side) ?: return false
            val crop = android.graphics.Rect(visible[0], visible[1], visible[2], visible[3])
            val scale = minOf(target.width() / crop.width(), target.height() / crop.height())
            val halfW = crop.width() * scale / 2f
            val halfH = crop.height() * scale / 2f
            val dst = android.graphics.RectF(target.centerX() - halfW, target.centerY() - halfH,
                target.centerX() + halfW, target.centerY() + halfH)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(sample, crop, dst, paint)
            return true
        } finally {
            drawable.bounds = old
            sample.recycle()
        }
    }

    // Right and bottom coordinates are exclusive. Ignore nearly transparent anti-alias halos.
    internal fun visibleBounds(pixels: IntArray, width: Int, height: Int): IntArray? {
        if (width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong()) return null
        var left = width; var top = height; var right = -1; var bottom = -1
        for (y in 0 until height) for (x in 0 until width) {
            if ((pixels[y * width + x] ushr 24) >= 24) {
                left = minOf(left, x); top = minOf(top, y)
                right = maxOf(right, x); bottom = maxOf(bottom, y)
            }
        }
        if (right < left || bottom < top) return null
        return intArrayOf(left, top, right + 1, bottom + 1)
    }

    /** Native shortcut: keep its art and identify the owning app in the corner.
     * Compatibility entry: app icon plus a meaningful action glyph. */
    private fun renderIcon(ctx: Context, source: Drawable, action: String? = null,
                           publisherBadge: Drawable? = null, publisherPackage: String? = null): Drawable? = runCatching {
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (!drawNormalized(ctx, canvas, source, android.graphics.RectF(3f, 3f, 125f, 125f))) {
            if (publisherBadge == null || !drawNormalized(ctx, canvas, publisherBadge,
                    android.graphics.RectF(3f, 3f, 125f, 125f))) return null
        }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        if (publisherBadge != null || action != null) {
            // A real transparent separation lets the Dock material show through in either
            // theme instead of painting a permanent dark border around the little icon.
            paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
            canvas.drawRoundRect(77f, 77f, 128f, 128f, 13f, 13f, paint)
            paint.xfermode = null
        }
        if (publisherBadge != null) {
            // Publisher logo alone, without a generic background or frame.
            drawNormalized(ctx, canvas, publisherBadge, android.graphics.RectF(80f, 80f, 126f, 126f))
        } else if (action != null) {
            // Clean, light action tile with a brand-colored glyph. The transparent seam
            // automatically adapts to solid and frosted glass in both themes.
            paint.color = 0xFFF9FAFC.toInt()
            canvas.drawRoundRect(80f, 80f, 126f, 126f, 12f, 12f, paint)
            paint.color = when (publisherPackage) {
                WECHAT -> 0xFF087F48.toInt()
                ALIPAY -> 0xFF126DDD.toInt()
                MEITUAN -> 0xFF966300.toInt()
                else -> 0xFF42688C.toInt()
            }
            paint.strokeWidth = 3.5f
            paint.strokeCap = android.graphics.Paint.Cap.ROUND
            paint.strokeJoin = android.graphics.Paint.Join.ROUND
            paint.style = android.graphics.Paint.Style.STROKE
            if (action == "scan") {
                for (x in listOf(88f, 117f)) for (y in listOf(88f, 117f)) {
                    val dx = if (x == 88f) 8f else -8f
                    val dy = if (y == 88f) 8f else -8f
                    canvas.drawLine(x, y, x + dx, y, paint)
                    canvas.drawLine(x, y, x, y + dy, paint)
                }
                canvas.drawLine(92f, 102.5f, 113f, 102.5f, paint)
            } else {
                val y0 = if (action == "pay") 117f else 88f
                val y1 = if (action == "pay") 88f else 117f
                val dy = if (action == "pay") 9f else -9f
                canvas.drawLine(102.5f, y0, 102.5f, y1, paint)
                canvas.drawLine(102.5f, y1, 93.5f, y1 + dy, paint)
                canvas.drawLine(102.5f, y1, 111.5f, y1 + dy, paint)
            }
        }
        BitmapDrawable(ctx.resources, bmp)
    }.getOrNull()

    private fun makeSearchKeys(label: String, translit: Transliterator?): List<String> {
        val normal = label.lowercase(Locale.ROOT)
        val latin = runCatching { translit?.transliterate(normal)?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        val words = latin.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        val full = words.joinToString("")
        val initials = words.joinToString("") { it.take(1) }
        fun t9(s: String) = s.mapNotNull {
            when (it) {
                in 'a'..'c' -> '2'; in 'd'..'f' -> '3'; in 'g'..'i' -> '4'
                in 'j'..'l' -> '5'; in 'm'..'o' -> '6'; in 'p'..'s' -> '7'
                in 't'..'v' -> '8'; in 'w'..'z' -> '9'; in '0'..'9' -> it; else -> null
            }
        }.joinToString("")
        return listOf(normal, full, initials, t9(full), t9(initials)).filter { it.isNotBlank() }
    }

    fun selectedApps(ctx: Context, query: String = ""): List<RootController.RecentApp> {
        val ids = enabledIds(ctx)
        val q = query.trim().replace(" ", "").lowercase(Locale.ROOT)
        return entries.asSequence().filter {
            (it.id in ids || it.legacyIds.any { alias -> alias in ids }) &&
                !AppFilterManager.isFiltered(it.pkg) && (q.isBlank() ||
                it.searchKeys.any { key -> key.contains(q) })
        }.map { RootController.RecentApp(it.id, it.dockLabel, it.component, it.icon, -1) }.toList()
    }

    /** Search entries not configured in the Dock, including alias-aware exclusion. */
    fun unselectedSearchApps(ctx: Context, query: String): List<RootController.RecentApp> {
        val q = query.trim().replace(" ", "").lowercase(Locale.ROOT)
        if (q.isBlank()) return emptyList()
        val ids = enabledIds(ctx)
        val snap = entries
        return snap.asSequence().filter {
            !selected(it.id, ids, snap) && !AppFilterManager.isFiltered(it.pkg) &&
                it.searchKeys.any { key -> key.contains(q) }
        }.map { RootController.RecentApp(it.id, it.label, it.component, it.icon, -1) }.toList()
    }

    fun launch(ctx: Context, app: RootController.RecentApp): Boolean {
        val entry = entries.firstOrNull { it.id == app.pkg } ?: return false
        return runCatching {
            if (entry.platformId != null) {
                val launcher = ctx.getSystemService(LauncherApps::class.java) ?: return false
                launcher.startShortcut(entry.pkg, entry.platformId, null, null, Process.myUserHandle())
            } else {
                val intents = entry.intents.map { safeIntent(ctx, entry.pkg, it) ?: return false }
                if (intents.isEmpty()) return false
                val first = intents.first()
                first.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Old WeChat versions may not expose the dispatcher. Reorder its main entry
                // without clearing the existing task in that narrow compatibility case only.
                if (entry.id == "${PREFIX}scan:$WECHAT" &&
                    first.component?.className == "com.tencent.mm.ui.LauncherUI") {
                    first.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                if (entry.id in actionIds) {
                    Log.i("HyperDock", "quick launch ${entry.id} -> ${first.component?.className}")
                }
                if (intents.size == 1) ctx.startActivity(first) else ctx.startActivities(intents.toTypedArray())
            }
            if (entry.manualCollect) {
                android.widget.Toast.makeText(ctx, "请在微信收付款页面选择二维码收款",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            true
        }.onFailure {
            if (entry.id in actionIds) Log.w("HyperDock", "quick launch failed ${entry.id}: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }
}
