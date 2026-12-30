package com.hyperdock.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import java.lang.ref.WeakReference

/**
 * 正式版设置页（V1.8）：
 *  - 贴底全宽半屏抽屉，专精 5 列大图标（58dp）+ 4 整行对齐（已移除 4 列模式）；
 *  - 2 档极简材质独立自由搭配（固色 / 磨砂玻璃）：主窗与底部悬浮按钮各自独立选择，默认均为磨砂玻璃；
 *  - 完整保留跟随系统 / 深色 / 浅色换肤、搜索键盘切换、屏蔽与隐藏应用入口、内置底角手势及权限智能收敛。
 */
class SettingsActivity : Activity() {

    companion object {
        private const val REQ_NOTIF = 1001
        private const val TAG = "HyperDock"

        const val PREFS = "hyperdock_prefs"
        const val KEY_TOUCH_DAEMON = "touch_daemon_enabled"
        const val KEY_TOUCH_LEFT = "touch_left_enabled"
        const val KEY_TOUCH_RIGHT = "touch_right_enabled"

        @JvmStatic
        fun cornerMask(ctx: Context): Int {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val legacy = prefs.getBoolean(KEY_TOUCH_DAEMON, true)
            return (if (prefs.getBoolean(KEY_TOUCH_LEFT, legacy)) 1 else 0) or
                (if (prefs.getBoolean(KEY_TOUCH_RIGHT, legacy)) 2 else 0)
        }

        @JvmStatic
        fun touchDaemonEnabled(ctx: Context): Boolean = cornerMask(ctx) != 0
    }

    private data class PermRow(
        val dot: View,
        val title: TextView,
        val detail: TextView,
        val action: TextView
    )

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var palette: DockTheme.Palette
    private var shortcutDialog: AlertDialog? = null
    private var shortcutGeneration = 0L

    private lateinit var scrollView: ScrollView
    private lateinit var tvAppName: TextView
    private lateinit var tvVersionBadge: TextView
    private lateinit var tvSubtitle: TextView

    private val cards = ArrayList<LinearLayout>()
    private val sectionTitles = ArrayList<TextView>()
    private val primaryTexts = ArrayList<TextView>()
    private val secondaryTexts = ArrayList<TextView>()
    private val dividers = ArrayList<View>()
    private val segmentContainers = ArrayList<LinearLayout>()

    private lateinit var serviceDot: View
    private lateinit var tvServiceTitle: TextView
    private lateinit var tvServiceDesc: TextView
    private lateinit var btnStart: TextView
    private lateinit var btnStop: TextView

    private lateinit var rowRoot: PermRow
    private lateinit var rowOverlay: PermRow
    private lateinit var rowA11y: PermRow
    private lateinit var rowBattery: PermRow

    private lateinit var segSystem: TextView
    private lateinit var segDark: TextView
    private lateinit var segLight: TextView

    private val panelStyleChips = LinkedHashMap<String, TextView>()
    private lateinit var tvPanelStyleDesc: TextView

    private val buttonStyleChips = LinkedHashMap<String, TextView>()
    private lateinit var tvButtonStyleDesc: TextView

    private lateinit var segKb26: TextView
    private lateinit var segKbT9: TextView

    private lateinit var tvBlockedDesc: TextView
    private lateinit var tvBlockedArrow: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvUpdateStatus: TextView

    private var okColor = 0xFF34C759.toInt()
    private var warnColor = 0xFFFF9F0A.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppFilterManager.init(this)
        palette = DockTheme.resolve(this)
        buildUi()
        applyThemeColors()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onResume() {
        super.onResume()
        val resolved = DockTheme.resolve(this)
        if (resolved.isDark != palette.isDark ||
            resolved.panelStyle != palette.panelStyle ||
            resolved.buttonStyle != palette.buttonStyle
        ) {
            palette = resolved
            applyThemeColors()
        }
        UpdateChecker.maybeCheck(this)
        updateBlockedSummary()
        updateSegmentStyles()
        refresh()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        palette = DockTheme.resolve(this, newConfig)
        applyThemeColors()
    }

    override fun onDestroy() {
        shortcutGeneration++
        shortcutDialog?.dismiss()
        shortcutDialog = null
        super.onDestroy()
    }

    /** Native multi-choice dialog in the existing Settings Activity; no new Activity,
     * shared Drawable instances, app-specific row inflation, or launch/task transition. */
    private fun openShortcutSettings(force: Boolean = false) {
        if (isFinishing || isDestroyed) return
        shortcutDialog?.dismiss()
        val generation = ++shortcutGeneration
        val existing = QuickShortcuts.all()
        if (!force && existing.isNotEmpty()) {
            showShortcutChoices(existing)
            return
        }

        val loading = try {
            AlertDialog.Builder(this)
                .setTitle("快捷启动")
                .setMessage("正在查找应用提供的快捷方式…")
                .setNegativeButton("取消", null)
                .create().also { dialog ->
                    shortcutDialog = dialog
                    dialog.setOnDismissListener {
                        if (shortcutDialog === dialog) {
                            shortcutDialog = null
                            shortcutGeneration++
                        }
                    }
                    dialog.show()
                }
        } catch (t: Throwable) {
            Log.e(TAG, "shortcut loading dialog failed", t)
            toast("暂时无法打开快捷启动设置")
            return
        }
        // Only retain app context and a weak Activity reference during the background scan.
        val context = applicationContext
        val owner = WeakReference(this)
        Thread({
            val failure = runCatching { QuickShortcuts.refreshIfNeeded(context, force) }.exceptionOrNull()
            if (failure != null) Log.e(TAG, "shortcut catalog dialog refresh failed", failure)
            Handler(Looper.getMainLooper()).post {
                owner.get()?.finishShortcutLoading(generation, failure == null)
            }
        }, "hd-shortcut-settings").start()
    }

    private fun finishShortcutLoading(generation: Long, refreshed: Boolean) {
        if (isFinishing || isDestroyed || generation != shortcutGeneration) return
        val loading = shortcutDialog
        shortcutDialog = null
        loading?.dismiss()
        val entries = QuickShortcuts.all()
        if (!refreshed && entries.isEmpty()) {
            toast("暂时无法读取快捷方式，请重试")
            return
        }
        showShortcutChoices(entries)
    }

    private fun showShortcutChoices(entries: List<QuickShortcuts.Entry>) {
        if (isFinishing || isDestroyed) return
        try {
            val builder = AlertDialog.Builder(this).setTitle("快捷启动")
                .setPositiveButton("完成", null)
                .setNeutralButton("刷新") { _, _ -> ui.post { openShortcutSettings(true) } }
            if (entries.isEmpty()) {
                builder.setMessage("未找到可用的应用快捷方式。部分应用仅支持系统桌面调用。")
            } else {
                val labels = entries.map {
                    it.label.replace('\n', ' ').take(80) +
                        if (it.compatibility) "（兼容入口）" else ""
                }.toTypedArray()
                val checked = BooleanArray(entries.size) { QuickShortcuts.isSelected(this, entries[it].id) }
                builder.setMultiChoiceItems(labels, checked) { dialog, index, enabled ->
                    if (index !in entries.indices) return@setMultiChoiceItems
                    if (!QuickShortcuts.setSelected(this, entries[index].id, enabled)) {
                        (dialog as? AlertDialog)?.listView?.setItemChecked(index, !enabled)
                        toast("设置未能保存")
                    } else {
                        DockOverlayService.current()?.refreshSearchCandidates()
                    }
                }
            }
            val dialog = builder.create()
            shortcutDialog = dialog
            dialog.setOnDismissListener { if (shortcutDialog === dialog) shortcutDialog = null }
            dialog.show()
            Log.i(TAG, "shortcut settings dialog ready: ${entries.size} entries")
        } catch (t: Throwable) {
            Log.e(TAG, "shortcut selection dialog failed", t)
            toast("暂时无法显示快捷启动设置")
        }
    }

    private fun buildUi() {
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }

        // 顶部标题栏
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvAppName = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
        }
        primaryTexts.add(tvAppName)

        tvVersionBadge = TextView(this).apply {
            text = "V" + runCatching {
                @Suppress("DEPRECATION")
                this@SettingsActivity.packageManager.getPackageInfo(this@SettingsActivity.packageName, 0)
                    .versionName.orEmpty().ifBlank { "2.5.6" }
            }.getOrDefault("2.5.6")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(10)
            }
        }
        headerRow.addView(tvAppName)
        tvVersionBadge.setOnClickListener { checkForUpdate() }
        tvVersionBadge.contentDescription = "当前版本，点击检查更新"
        headerRow.addView(tvVersionBadge)
        content.addView(headerRow)

        tvSubtitle = TextView(this).apply {
            text = getString(R.string.subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(18)
            }
        }
        secondaryTexts.add(tvSubtitle)
        content.addView(tvSubtitle)

        // ===== 卡片 1：运行状态与总控 =====
        val serviceCard = addCard(content, 0)
        val svcHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        serviceDot = makeDot()
        val svcTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        }
        tvServiceTitle = TextView(this).apply {
            text = "悬浮层：检测中…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        primaryTexts.add(tvServiceTitle)

        tvServiceDesc = TextView(this).apply {
            text = "检查运行与缓存状态中"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        secondaryTexts.add(tvServiceDesc)
        svcTextCol.addView(tvServiceTitle)
        svcTextCol.addView(tvServiceDesc)
        svcHeader.addView(serviceDot)
        svcHeader.addView(svcTextCol)
        serviceCard.addView(svcHeader)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        btnStart = makeActionButton("启动悬浮层") { toggleService() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        btnStop = makeActionButton("停止") { stopService() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(44)).apply {
                marginStart = dp(10)
            }
        }
        btnRow.addView(btnStart)
        btnRow.addView(btnStop)
        serviceCard.addView(btnRow)

        // ===== 卡片 2：外观与交互 =====
        addSectionTitle(content, "外观与交互")
        val prefCard = addCard(content, 6)

        // 主题模式
        prefCard.addView(makeRowTitle("主题模式"))
        val themeBar = makeSegmentContainer()
        segSystem = makeSegmentItem("跟随系统") { onSelectTheme(DockTheme.MODE_SYSTEM) }
        segDark = makeSegmentItem("深色") { onSelectTheme(DockTheme.MODE_DARK) }
        segLight = makeSegmentItem("浅色") { onSelectTheme(DockTheme.MODE_LIGHT) }
        themeBar.addView(segSystem)
        themeBar.addView(segDark)
        themeBar.addView(segLight)
        prefCard.addView(themeBar)

        addDivider(prefCard)

        // 主窗口材质（2 档独立选择：固色 / 磨砂玻璃）
        prefCard.addView(makeRowTitle("主窗口材质"))
        addStyleRow(prefCard, panelStyleChips) { style -> onSelectPanelStyle(style) }
        tvPanelStyleDesc = makeSubHint()
        prefCard.addView(tvPanelStyleDesc)

        addDivider(prefCard)

        // 内部按钮材质（搜索胶囊 / 设置圆钮，独立 3 档）
        prefCard.addView(makeRowTitle("悬浮按钮材质（搜索 / 设置）"))
        addStyleRow(prefCard, buttonStyleChips) { style -> onSelectButtonStyle(style) }
        tvButtonStyleDesc = makeSubHint()
        prefCard.addView(tvButtonStyleDesc)

        addDivider(prefCard)

        // 默认搜索键盘
        prefCard.addView(makeRowTitle("默认搜索键盘"))
        val kbBar = makeSegmentContainer()
        segKb26 = makeSegmentItem("26 键") { onSelectKeyboard(false) }
        segKbT9 = makeSegmentItem("九宫格") { onSelectKeyboard(true) }
        kbBar.addView(segKb26)
        kbBar.addView(segKbT9)
        prefCard.addView(kbBar)

        addDivider(prefCard)
        val searchShortcutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        val searchShortcutCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchShortcutCol.addView(makeRowTitle("搜索其他快捷方式"))
        searchShortcutCol.addView(makeSubHint().apply { text = "开启后可搜索未添加到 Dock 快捷栏的应用快捷方式" })
        searchShortcutRow.addView(searchShortcutCol)
        searchShortcutRow.addView(Switch(this).apply {
            contentDescription = "搜索其他快捷方式"
            isChecked = DockTheme.searchOtherShortcuts(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                DockTheme.setSearchOtherShortcuts(this@SettingsActivity, checked)
                DockOverlayService.current()?.refreshSearchCandidates()
            }
        })
        prefCard.addView(searchShortcutRow)

        addDivider(prefCard)

        // 屏蔽与隐藏应用
        val blockedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, BlockedAppsActivity::class.java))
            }
        }
        val blockedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvBlockedTitle = TextView(this).apply {
            text = getString(R.string.blocked_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        primaryTexts.add(tvBlockedTitle)
        tvBlockedDesc = TextView(this).apply {
            text = getString(R.string.blocked_desc_default)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        secondaryTexts.add(tvBlockedDesc)
        blockedCol.addView(tvBlockedTitle)
        blockedCol.addView(tvBlockedDesc)

        tvBlockedArrow = TextView(this).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(8), 0, dp(2), 0)
        }
        secondaryTexts.add(tvBlockedArrow)
        blockedRow.addView(blockedCol)
        blockedRow.addView(tvBlockedArrow)
        prefCard.addView(blockedRow)

        addDivider(prefCard)

        // 快捷启动
        val shortcutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener {
                openShortcutSettings()
            }
        }
        val shortcutCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        shortcutCol.addView(makeRowTitle("快捷启动"))
        val shortcutHint = makeSubHint().apply { text = "管理应用内快捷方式，显示在 Dock 上方" }
        shortcutCol.addView(shortcutHint)
        val shortcutArrow = TextView(this).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(8), 0, dp(2), 0)
        }
        secondaryTexts.add(shortcutArrow)
        shortcutRow.addView(shortcutCol)
        shortcutRow.addView(shortcutArrow)
        prefCard.addView(shortcutRow)
        addDivider(prefCard)
        // 内置底角手势：单侧关闭时，该侧触摸原样透传，供系统或第三方使用。
        fun addCornerSwitch(title: String, bit: Int, key: String) {
            val touchRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(2))
            }
            val touchCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTouchTitle = TextView(this).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
            }
            primaryTexts.add(tvTouchTitle)
            val tvTouchDesc = TextView(this).apply {
                text = "向上斜滑唤出 Dock；关闭后此侧可使用系统或第三方手势"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            }
            secondaryTexts.add(tvTouchDesc)
            touchCol.addView(tvTouchTitle)
            touchCol.addView(tvTouchDesc)

            val swTouch = Switch(this).apply {
                isChecked = (cornerMask(this@SettingsActivity) and bit) != 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
                setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
                    getSharedPreferences(PREFS, MODE_PRIVATE)
                        .edit().putBoolean(key, checked).apply()
                    val mask = cornerMask(this@SettingsActivity)
                    DockOverlayService.touchDaemonEnabled = mask != 0
                    DockOverlayService.current()?.applyCornerMask(mask)
                    refresh()
                }
            }
            touchRow.addView(touchCol)
            touchRow.addView(swTouch)
            prefCard.addView(touchRow)
        }
        addCornerSwitch("左下角手势", 1, KEY_TOUCH_LEFT)
        addDivider(prefCard)
        addCornerSwitch("右下角手势", 2, KEY_TOUCH_RIGHT)

        // ===== 卡片 3：环境与权限 =====
        addSectionTitle(content, "环境与权限")
        val permCard = addCard(content, 6)
        rowRoot = addPermRow(permCard, "Root 权限", "检测中…", "授权") { requestRoot() }
        addDivider(permCard)
        rowOverlay = addPermRow(permCard, "悬浮窗权限", "检测中…", "去开启") { requestOverlay() }
        addDivider(permCard)
        rowA11y = addPermRow(permCard, "无障碍窗口宿主", "检测中…", "一键开启") { enableA11y() }
        addDivider(permCard)
        rowBattery = addPermRow(permCard, "后台保活（忽略电池优化）", "检测中…", "去设置") { requestIgnoreBattery() }

        // ===== 版本更新：默认关闭自动联网，手动检查始终可用 =====
        addSectionTitle(content, "版本更新")
        val updateCard = addCard(content, 6)
        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val autoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        autoCol.addView(makeRowTitle("自动检查更新"))
        autoCol.addView(makeSubHint().apply {
            text = "开启后使用 Dock 时通常每天检查一次 GitHub；不自动下载或安装"
        })
        autoRow.addView(autoCol)
        autoRow.addView(Switch(this).apply {
            isChecked = UpdateChecker.enabled(this@SettingsActivity)
            contentDescription = "自动检查更新"
            setOnCheckedChangeListener { _, checked ->
                UpdateChecker.setEnabled(this@SettingsActivity, checked)
                if (checked) toast("已开启自动检查更新")
            }
        })
        updateCard.addView(autoRow)
        addDivider(updateCard)
        val checkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { checkForUpdate() }
        }
        val checkCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        checkCol.addView(makeRowTitle("检查更新"))
        tvUpdateStatus = makeSubHint().apply { text = "查看 GitHub 正式发行版" }
        checkCol.addView(tvUpdateStatus)
        checkRow.addView(checkCol)
        checkRow.addView(TextView(this).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(8), 0, dp(2), 0)
            secondaryTexts.add(this)
        })
        updateCard.addView(checkRow)

        // ===== 底部简明用法 =====
        addSectionTitle(content, "快捷手势说明")
        val hintCard = addCard(content, 6)
        tvHint = TextView(this).apply {
            text = getString(R.string.hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        secondaryTexts.add(tvHint)
        hintCard.addView(tvHint)

        scrollView.addView(content)
        setContentView(scrollView)
    }

    private fun checkForUpdate() {
        if (isFinishing || isDestroyed) return
        val owner = WeakReference(this)
        if (UpdateChecker.checkNow(applicationContext) { result ->
                owner.get()?.showUpdateResult(result)
            }) {
            tvUpdateStatus.text = "正在检查更新…"
            toast("正在检查更新")
        } else {
            toast("正在检查，请稍后再试")
        }
    }

    private fun showUpdateResult(result: UpdateChecker.Result) {
        if (isFinishing || isDestroyed) return
        val message = when {
            result.error != null -> result.error
            result.newer -> "当前 v" + result.current + "，最新 v" + result.latest + "。"
            result.latest == result.current -> "当前已是最新版本（v" + result.current + "）"
            else -> "本机 v" + result.current + "，最新正式版 v" + result.latest + "。无需更新。"
        }
        tvUpdateStatus.text = message
        val builder = AlertDialog.Builder(this)
            .setTitle(if (result.newer) "发现新版本" else "检查更新")
            .setMessage(message)
            .setNegativeButton("关闭", null)
        if (result.newer || result.error != null) {
            builder.setPositiveButton("打开 GitHub 发布页") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.RELEASE_PAGE)))
                } catch (_: Exception) { toast("无法打开浏览器") }
            }
        }
        builder.show()
    }

    /** 构建单行 3 档材质选择器：固色 / 磨砂玻璃 */
    private fun addStyleRow(
        parent: LinearLayout,
        targetMap: MutableMap<String, TextView>,
        onSelect: (String) -> Unit
    ) {
        val row = makeSegmentContainer(topMarginDp = 8)
        for (st in DockTheme.ALL_STYLES) {
            val item = makeSegmentItem(DockTheme.styleDisplayName(st)) { onSelect(st) }
            targetMap[st] = item
            row.addView(item)
        }
        parent.addView(row)
    }

    private fun makeSubHint(): TextView =
        TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }.also { secondaryTexts.add(it) }

    private fun addSectionTitle(parent: LinearLayout, title: String) {
        val tv = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
                marginStart = dp(4)
            }
        }
        sectionTitles.add(tv)
        parent.addView(tv)
    }

    private fun addCard(parent: LinearLayout, topMarginDp: Int): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(topMarginDp)
            }
        }
        cards.add(card)
        parent.addView(card)
        return card
    }

    private fun addDivider(parent: LinearLayout) {
        val v = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        }
        dividers.add(v)
        parent.addView(v)
    }

    private fun makeRowTitle(text: String): TextView {
        val tv = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        primaryTexts.add(tv)
        return tv
    }

    private fun makeSegmentContainer(topMarginDp: Int = 8): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            ).apply { topMargin = dp(topMarginDp) }
        }.also { segmentContainers.add(it) }

    private fun makeSegmentItem(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { onClick() }
        }

    private fun makeActionButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { onClick() }
        }

    private fun makeDot(): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9))
        }

    private fun addPermRow(
        parent: LinearLayout,
        titleText: String,
        initialDetail: String,
        actionLabel: String,
        onAction: () -> Unit
    ): PermRow {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = makeDot()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        }
        val title = TextView(this).apply {
            text = titleText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        primaryTexts.add(title)
        val detail = TextView(this).apply {
            text = initialDetail
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(1) }
        }
        secondaryTexts.add(detail)
        col.addView(title)
        col.addView(detail)

        val action = TextView(this).apply {
            text = actionLabel
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener { onAction() }
        }
        row.addView(dot)
        row.addView(col)
        row.addView(action)
        parent.addView(row)
        return PermRow(dot, title, detail, action)
    }

    private fun applyThemeColors() {
        val p = palette
        val pageBg = if (p.isDark) 0xFF0E111A.toInt() else 0xFFF2F4F8.toInt()
        val cardBg = if (p.isDark) 0xFF171B26.toInt() else 0xFFFFFFFF.toInt()
        val segBg = if (p.isDark) 0xFF0F131D.toInt() else 0xFFE9ECF2.toInt()
        val cardStroke = if (p.isDark) 0x24FFFFFF else 0x1A000000
        okColor = if (p.isDark) 0xFF34D399.toInt() else 0xFF16A34A.toInt()
        warnColor = if (p.isDark) 0xFFFBBF24.toInt() else 0xFFD97706.toInt()

        scrollView.setBackgroundColor(pageBg)
        applySystemBars(pageBg, !p.isDark)

        for (c in cards) {
            c.background = roundRect(cardBg, dp(16), cardStroke, 1)
        }
        for (tv in sectionTitles) tv.setTextColor(p.textMuted)
        for (tv in primaryTexts) tv.setTextColor(p.textPrimary)
        for (tv in secondaryTexts) tv.setTextColor(p.textSecondary)
        for (d in dividers) d.setBackgroundColor(p.divider)

        tvVersionBadge.setTextColor(p.accent)
        tvVersionBadge.background = roundRect(p.accentBg, dp(8), 0, 0)

        btnStart.setTextColor(0xFFFFFFFF.toInt())
        btnStart.background = roundRect(p.accent, dp(12), 0, 0)

        btnStop.setTextColor(p.textPrimary)
        btnStop.background = roundRect(segBg, dp(12), cardStroke, 1)

        for (bar in segmentContainers) {
            bar.background = roundRect(segBg, dp(10), 0, 0)
        }

        stylePermAction(rowRoot.action)
        stylePermAction(rowOverlay.action)
        stylePermAction(rowA11y.action)
        stylePermAction(rowBattery.action)

        updateSegmentStyles()
    }

    private fun stylePermAction(tv: TextView) {
        tv.setTextColor(palette.accent)
        tv.background = roundRect(palette.accentBg, dp(10), 0, 0)
    }

    private fun applySystemBars(bgColor: Int, lightIcons: Boolean) {
        try {
            window.statusBarColor = bgColor
            window.navigationBarColor = bgColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ctrl = window.insetsController
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                ctrl?.setSystemBarsAppearance(if (lightIcons) mask else 0, mask)
            } else {
                @Suppress("DEPRECATION")
                var flags = window.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                flags = if (lightIcons) {
                    flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                } else {
                    flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                }
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = flags
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateSegmentStyles() {
        val mode = DockTheme.getMode(this)
        styleSegment(segSystem, mode == DockTheme.MODE_SYSTEM)
        styleSegment(segDark, mode == DockTheme.MODE_DARK)
        styleSegment(segLight, mode == DockTheme.MODE_LIGHT)

        val pStyle = DockTheme.getPanelStyle(this)
        for ((st, tv) in panelStyleChips) {
            styleSegment(tv, st == pStyle)
        }
        tvPanelStyleDesc.text = when (pStyle) {
            DockTheme.STYLE_SOLID -> "固色：100% 不透明纯色底，零模糊零折射，极致省电"
            else -> "磨砂玻璃（默认）：blur=50(175px) 实时硬件模糊 + 10% 轻雾透底 + 22% 顶边高光"
        }

        val bStyle = DockTheme.getButtonStyle(this)
        for ((st, tv) in buttonStyleChips) {
            styleSegment(tv, st == bStyle)
        }
        tvButtonStyleDesc.text = when (bStyle) {
            DockTheme.STYLE_SOLID -> "悬浮搜索胶囊与设置圆钮采用 100% 不透明纯色，对比最醒目"
            else -> "悬浮按钮启用磨砂玻璃：blur=31 + 0% 纯净透底 + 155% 饱和度 + 0.6dp 边缘微色散 + 12% 轻高光边"
        }

        val t9 = DockTheme.isKeyboardT9(this)
        styleSegment(segKb26, !t9)
        styleSegment(segKbT9, t9)
    }

    private fun styleSegment(tv: TextView, selected: Boolean) {
        val p = palette
        if (selected) {
            tv.background = roundRect(p.accent, dp(8), 0, 0)
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.typeface = Typeface.DEFAULT_BOLD
        } else {
            tv.background = null
            tv.setTextColor(p.textSecondary)
            tv.typeface = Typeface.DEFAULT
        }
    }

    private fun onSelectTheme(mode: String) {
        if (DockTheme.getMode(this) == mode) return
        DockTheme.setMode(this, mode)
        palette = DockTheme.resolve(this)
        applyThemeColors()
        DockOverlayService.current()?.applyThemeAndKeyboard()
        refresh()
    }

    private fun onSelectPanelStyle(style: String) {
        if (DockTheme.getPanelStyle(this) == style) return
        DockTheme.setPanelStyle(this, style)
        palette = DockTheme.resolve(this)
        updateSegmentStyles()
        DockOverlayService.current()?.applyThemeAndKeyboard()
    }

    private fun onSelectButtonStyle(style: String) {
        if (DockTheme.getButtonStyle(this) == style) return
        DockTheme.setButtonStyle(this, style)
        palette = DockTheme.resolve(this)
        updateSegmentStyles()
        DockOverlayService.current()?.applyThemeAndKeyboard()
    }

    private fun onSelectKeyboard(t9: Boolean) {
        if (DockTheme.isKeyboardT9(this) == t9) return
        DockTheme.setKeyboardT9(this, t9)
        updateSegmentStyles()
        DockOverlayService.current()?.applyThemeAndKeyboard()
    }

    private fun updateBlockedSummary() {
        val n = AppFilterManager.getManualBlocked(this).size
        val auto = if (AppFilterManager.isHideSystemHiddenEnabled(this)) "已开" else "已关"
        tvBlockedDesc.text = "手动屏蔽 $n 个 · 自动过滤系统隐藏$auto"
    }

    private fun refresh() {
        val overlayOk = Settings.canDrawOverlays(this)
        updatePermRow(
            rowOverlay,
            ok = overlayOk,
            detailText = if (overlayOk) "已授予" else "未授予（显示在其他应用上层）",
            showAction = !overlayOk
        )

        val a11yOn = DockAccessibilityService.isConnected()
        val a11ySet = DockAccessibilityService.isEnabledInSettings(this)
        updatePermRow(
            rowA11y,
            ok = a11yOn,
            detailText = when {
                a11yOn -> "已连接（2032 悬浮宿主）"
                a11ySet -> "已勾选，正在等待系统拉起…"
                else -> "未开启（缺少它 HyperOS 会隐藏悬浮窗）"
            },
            showAction = !a11yOn
        )

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(packageName) == true
        updatePermRow(
            rowBattery,
            ok = batteryOk,
            detailText = if (batteryOk) "已忽略电池优化" else "建议开启，防止后台被系统回收",
            showAction = !batteryOk
        )

        val running = DockOverlayService.isRunning()
        val daemonOn = if (running) DockOverlayService.touchDaemonEnabled else touchDaemonEnabled(this)
        setDotColor(serviceDot, if (running) okColor else warnColor)
        tvServiceTitle.text = if (running) "悬浮层运行中" else "悬浮层未启动"
        tvServiceDesc.text = when {
            running && daemonOn -> "内置底角手势 · 空闲 0% CPU 唤醒"
            running -> "外部手势唤起模式 · 透明背板"
            else -> "点击下方按钮启动，支持开机自启"
        }
        btnStart.text = if (running) "重启悬浮层" else "启动悬浮层"
        btnStop.visibility = if (running) View.VISIBLE else View.GONE

        Thread({
            val root = RootShell.hasRoot()
            val daemon = RootShell.isDaemonAlive()
            val cached = RootController.cacheAgeMs()
            ui.post {
                updatePermRow(
                    rowRoot,
                    ok = root,
                    detailText = if (root) {
                        "已授予 · su 常驻${if (daemon) "已连接" else "待重连"}"
                    } else {
                        "未授予（读取最近任务与底角手势必需）"
                    },
                    showAction = !root
                )
                if (running && cached < Long.MAX_VALUE) {
                    val base = tvServiceDesc.text.toString().substringBefore(" · 缓存")
                    tvServiceDesc.text = "$base · 缓存 ${cached / 1000}s"
                }
            }
        }, "hyperdock-status").start()
    }

    private fun updatePermRow(row: PermRow, ok: Boolean, detailText: String, showAction: Boolean) {
        setDotColor(row.dot, if (ok) okColor else warnColor)
        row.detail.text = detailText
        row.action.visibility = if (showAction) View.VISIBLE else View.GONE
    }

    private fun setDotColor(dot: View, color: Int) {
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun requestRoot() {
        toast("正在申请 Root 授权…")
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
            refresh()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun enableA11y() {
        if (DockAccessibilityService.isConnected()) {
            toast("无障碍服务已连接")
            refresh()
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
            val landed = try {
                Settings.Secure.getString(
                    contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty().contains(cn)
            } catch (_: Throwable) {
                false
            }
            Log.i(TAG, "a11y write cur='$cur' next='$next' w=$w1/$w2 landed=$landed")
            ui.post {
                if (landed) {
                    toast("已写入，等待系统拉起无障碍宿主…")
                    for (d in longArrayOf(1_500L, 3_500L, 6_000L, 9_000L)) {
                        ui.postDelayed({ refresh() }, d)
                    }
                } else {
                    toast("自动写入被拒绝，请在设置页手动开启「${getString(R.string.a11y_label)}」")
                    try {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (t: Throwable) {
                        toast("无法打开无障碍设置：${t.javaClass.simpleName}")
                    }
                }
            }
        }, "hyperdock-a11y").start()
    }

    private fun toggleService() {
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            requestOverlay()
            return
        }
        if (!DockAccessibilityService.isConnected()) {
            toast("提示：无障碍宿主未连接，HyperOS 可能隐藏悬浮窗")
        }
        val svc = Intent(this, DockOverlayService::class.java)
        if (DockOverlayService.isRunning()) {
            stopService(svc)
            toast("正在重启悬浮层…")
        } else {
            toast("悬浮层已启动")
        }
        startForegroundService(svc)
        ui.postDelayed({ refresh() }, 700)
    }

    private fun stopService() {
        stopService(Intent(this, DockOverlayService::class.java))
        ui.postDelayed({ refresh() }, 400)
        toast("悬浮层已停止")
    }

    private fun requestIgnoreBattery() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("已忽略电池优化")
            refresh()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Throwable) {
                toast("无法打开电池设置：${e.javaClass.simpleName}")
            }
        }
    }

    private fun roundRect(fill: Int, radiusPx: Int, strokeColor: Int, strokeW: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx.toFloat()
            if (strokeW > 0 && strokeColor != 0) setStroke(strokeW, strokeColor)
        }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
