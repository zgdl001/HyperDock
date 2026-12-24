package com.hyperdock.app

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * 原生「屏蔽与隐藏应用」管理页（零第三方依赖，自动适配深/浅色主题）：
 *  - 顶部开关：自动不显示系统隐藏/停用的应用；
 *  - 搜索框 + 应用勾选列表：已屏蔽应用置顶，点击整行即可屏蔽或取消屏蔽，实时同步生效。
 */
class BlockedAppsActivity : Activity() {

    private data class RowItem(
        val pkg: String,
        val label: String,
        val labelLower: String,
        val pinyinFull: String,
        val pinyinInitials: String,
        val isSystemHidden: Boolean
    )

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var palette: DockTheme.Palette
    private lateinit var subtitleTv: TextView
    private lateinit var clearBtn: TextView
    private lateinit var autoHideSwitch: Switch
    private lateinit var searchEt: EditText
    private lateinit var listView: ListView

    private var allItems: List<RowItem> = emptyList()
    private var shownItems: List<RowItem> = emptyList()
    private var query: String = ""
    private var changed = false

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = shownItems.size
        override fun getItem(position: Int): RowItem = shownItems[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val holder: Holder
            if (convertView == null) {
                row = LinearLayout(this@BlockedAppsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                val icon = ImageView(this@BlockedAppsActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        marginEnd = dp(12)
                    }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val col = LinearLayout(this@BlockedAppsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val nameTv = TextView(this@BlockedAppsActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(palette.textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val pkgTv = TextView(this@BlockedAppsActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(palette.textSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                col.addView(nameTv)
                col.addView(pkgTv)

                val cb = CheckBox(this@BlockedAppsActivity).apply {
                    isClickable = false
                    isFocusable = false
                }
                row.addView(icon)
                row.addView(col)
                row.addView(cb)
                holder = Holder(icon, nameTv, pkgTv, cb)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as Holder
            }

            val item = shownItems[position]
            val blocked = AppFilterManager.isBlockedManually(this@BlockedAppsActivity, item.pkg)
            holder.pkg = item.pkg
            holder.nameTv.text = if (item.isSystemHidden) "${item.label}  [系统隐藏]" else item.label
            holder.nameTv.setTextColor(if (blocked) palette.accent else palette.textPrimary)
            holder.pkgTv.text = item.pkg
            holder.cb.isChecked = blocked

            val bmp = IconBitmapCache.get(item.pkg)
            if (bmp != null) {
                holder.icon.setImageBitmap(bmp)
            } else {
                holder.icon.setImageDrawable(null)
                IconBitmapCache.request(this@BlockedAppsActivity, item.pkg, null) {
                    if (holder.pkg == item.pkg) {
                        IconBitmapCache.get(item.pkg)?.let { holder.icon.setImageBitmap(it) }
                    }
                }
            }
            return row
        }
    }

    private class Holder(
        val icon: ImageView,
        val nameTv: TextView,
        val pkgTv: TextView,
        val cb: CheckBox,
        var pkg: String = ""
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppFilterManager.init(this)
        palette = DockTheme.resolve(this)

        val rootBg = if (palette.isDark) 0xFF0E111A.toInt() else 0xFFF4F6FA.toInt()
        val cardBg = if (palette.isDark) 0xFF181D2B.toInt() else 0xFFFFFFFF.toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(rootBg)
            fitsSystemWindows = true
        }

        // 顶部栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(14), dp(10))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(palette.textPrimary)
            setPadding(dp(6), dp(4), dp(12), dp(4))
            setOnClickListener { finish() }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            text = "屏蔽与隐藏应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(palette.textPrimary)
        }
        subtitleTv = TextView(this).apply {
            text = "正在扫描应用…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.textSecondary)
        }
        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)

        clearBtn = TextView(this).apply {
            text = "清空屏蔽"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.accent)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                AppFilterManager.clearManualBlocked(this@BlockedAppsActivity)
                changed = true
                resortAndRefresh()
                notifyFilterChanged()
                Toast.makeText(this@BlockedAppsActivity, "已清空手动屏蔽名单", Toast.LENGTH_SHORT).show()
            }
        }
        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(clearBtn)
        root.addView(topBar)

        // 系统隐藏自动过滤开关卡片
        val switchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), palette.panelStroke)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(14), dp(4), dp(14), dp(10))
            }
        }
        val swTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val swTitle = TextView(this).apply {
            text = "自动过滤系统隐藏/停用应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(palette.textPrimary)
        }
        val swDesc = TextView(this).apply {
            text = "不在最近应用、全部应用和搜索中展示系统已隐藏或冻结的应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(palette.textSecondary)
        }
        swTextCol.addView(swTitle)
        swTextCol.addView(swDesc)

        autoHideSwitch = Switch(this).apply {
            isChecked = AppFilterManager.isHideSystemHiddenEnabled(this@BlockedAppsActivity)
            setOnCheckedChangeListener { _, isChecked ->
                AppFilterManager.setHideSystemHiddenEnabled(this@BlockedAppsActivity, isChecked)
                changed = true
                if (isChecked) {
                    thread(name = "hd-filter-probe") {
                        AppFilterManager.refreshSystemHiddenApps(this@BlockedAppsActivity, force = true)
                        ui.post {
                            reloadRowsFromCatalog()
                            notifyFilterChanged()
                        }
                    }
                } else {
                    updateSubtitle()
                    notifyFilterChanged()
                }
            }
        }
        switchCard.addView(swTextCol)
        switchCard.addView(autoHideSwitch)
        root.addView(switchCard)

        // 搜索框
        searchEt = EditText(this).apply {
            hint = "搜索应用名、拼音或包名…"
            setHintTextColor(palette.textMuted)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), palette.panelStroke)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(14), 0, dp(14), dp(8))
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    applyFilter()
                }
            })
        }
        root.addView(searchEt)

        // 应用列表
        listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            dividerHeight = 1
            adapter = this@BlockedAppsActivity.adapter
            setOnItemClickListener { _, _, pos, _ ->
                val item = shownItems.getOrNull(pos) ?: return@setOnItemClickListener
                val nowBlocked = !AppFilterManager.isBlockedManually(this@BlockedAppsActivity, item.pkg)
                AppFilterManager.setBlocked(this@BlockedAppsActivity, item.pkg, nowBlocked)
                changed = true
                updateSubtitle()
                this@BlockedAppsActivity.adapter.notifyDataSetChanged()
                notifyFilterChanged()
            }
        }
        root.addView(listView)
        setContentView(root)

        loadAppsAsync()
    }

    private fun loadAppsAsync() {
        thread(name = "hd-blocked-load") {
            AppCatalog.refreshIfNeeded(this, force = !AppCatalog.isLoaded)
            AppFilterManager.refreshSystemHiddenApps(this, force = true)
            ui.post { reloadRowsFromCatalog() }
        }
    }

    private fun reloadRowsFromCatalog() {
        val raw = AppCatalog.allLaunchableEntries()
        allItems = raw.map { e ->
            RowItem(
                pkg = e.pkg,
                label = e.label,
                labelLower = e.labelLower,
                pinyinFull = e.pinyinFull,
                pinyinInitials = e.pinyinInitials,
                isSystemHidden = AppFilterManager.isSystemHidden(e.pkg)
            )
        }
        resortAndRefresh()
    }

    private fun resortAndRefresh() {
        val manual = AppFilterManager.getManualBlocked(this)
        allItems = allItems.sortedWith(
            compareByDescending<RowItem> { it.pkg in manual }
                .thenByDescending { it.isSystemHidden }
                .thenBy { it.labelLower }
        )
        applyFilter()
        updateSubtitle()
    }

    private fun applyFilter() {
        val q = query
        shownItems = if (q.isEmpty()) {
            allItems
        } else {
            allItems.filter {
                it.labelLower.contains(q) ||
                    it.pinyinInitials.contains(q) ||
                    it.pinyinFull.contains(q) ||
                    it.pkg.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun updateSubtitle() {
        val m = AppFilterManager.getManualBlocked(this).size
        val s = AppFilterManager.getSystemHidden().size
        subtitleTv.text = "手动屏蔽 $m 个 · 自动识别系统隐藏 $s 个"
        clearBtn.visibility = if (m > 0) View.VISIBLE else View.GONE
    }

    private fun notifyFilterChanged() {
        try {
            DockOverlayService.onFilterChanged()
        } catch (_: Throwable) {
        }
    }

    override fun onPause() {
        super.onPause()
        if (changed) {
            changed = false
            notifyFilterChanged()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
