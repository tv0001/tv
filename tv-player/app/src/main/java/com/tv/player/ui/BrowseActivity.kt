package com.tv.player.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.tv.player.R
import com.tv.player.core.Browse
import com.tv.player.core.Cms
import com.tv.player.core.Hot
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 分类筛选：豆瓣片单按电影 / 剧集、类型、地区、年代等筛选（见 Browse），滚到底自动加载下一页。
 * 点一部就回到发现页，在所有源里搜这个片名（和点热播榜一样）。
 * 筛选行是海报网格的第一项，往下翻时跟着滚走。电视上再参照腾讯视频、爱奇艺的电视版：焦点在海报里时筛选行收成一个
 * 摘要按钮（「筛选：剧集 · 电视剧 · 全部 · 综合排序」），进页面时也是收起的；按确认或从第一排海报按上就展开。
 */
class BrowseActivity : BaseActivity() {
    companion object {
        fun start(context: Context) = context.startActivity(Intent(context, BrowseActivity::class.java))
    }

    private lateinit var rows: LinearLayout
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView
    private val adapter = HotAdapter(::open, grid = true)
    private var kind = "tv"
    private val selected = LinkedHashMap<String, String>()
    private var sort = "T"
    private var categories: List<Browse.Category> = emptyList()
    private var sorts: List<Pair<String, String>> = emptyList()
    private var items: List<Hot.Item> = emptyList()
    private var total = 0
    private var nextStart = 0
    private var end = false
    private var loading: Job? = null
    private var span = 3 // 网格列数，转屏时重算
    private lateinit var header: View
    private lateinit var summary: TextView
    private var expanded = true // 筛选行是否展开；只有电视会收起
    private var failNoted = false // 后续页加载失败已经提示过（连续失败只提示一次）

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)
        grid = findViewById(R.id.browseGrid)
        span = gridSpan()
        grid.layoutManager = GridLayoutManager(this, span).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (position == 0) spanCount else 1
            }
        }
        // 表头按网格的子项来生成布局参数，要在设好 LayoutManager 之后再建
        header = LayoutInflater.from(this).inflate(R.layout.view_browse_header, grid, false)
        rows = header.findViewById(R.id.filterRows)
        status = header.findViewById(R.id.browseStatus)
        summary = header.findViewById(R.id.filterSummary)
        summary.setOnClickListener { setExpanded(true, fromBelow = false) }
        // 电视：第一排海报聚焦时放大 1.1 倍，往上要留出余量，不然压住状态那行字
        if (isTv()) header.setPadding(0, 0, 0, dp(16))
        grid.adapter = ConcatAdapter(HeaderAdapter(header), adapter)
        grid.isFocusable = false
        // 电视：左右让出 5% 安全区（海报再往里 12dp，聚焦放大不被裁），上面让出安全区，下面留出放大的余量。
        // 顶部和左右的系统栏由外层让开；底部的导航栏只加在网格的内边距上，海报能一直画到屏幕底边
        val side = if (isTv()) dp(60) else dp(12)
        val top = if (isTv()) dp(27) else dp(8)
        val bottom = if (isTv()) dp(16) else dp(8)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.browseRoot)) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(bars.left, bars.top, bars.right, 0)
            grid.setPadding(side, top, side, bottom + bars.bottom)
            insets
        }
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val last = (rv.layoutManager as GridLayoutManager).findLastVisibleItemPosition() - 1 // 减掉表头
                if (last >= items.size - span * 2) more()
            }
        })
        grid.viewTreeObserver.addOnGlobalFocusChangeListener { old, now ->
            val holder = now?.let { grid.findContainingViewHolder(it) } ?: return@addOnGlobalFocusChangeListener
            val fromPoster = old != null && grid.findContainingViewHolder(old)?.bindingAdapter === adapter
            if (holder.bindingAdapter !== adapter) {
                // 电视：从第一排海报按上落到摘要按钮，展开筛选，焦点放在最下面一行（离海报最近）
                if (now === summary && fromPoster) setExpanded(true, fromBelow = true)
                // 焦点从海报回到筛选行：整块表头滚回来，不要只露出一半。在筛选行之间移动不用管；
                // 表头比屏幕还高时（手机横屏）也不滚，不然刚聚焦的那一行会被推出屏幕
                else if (fromPoster && header.height <= grid.height - grid.paddingTop - grid.paddingBottom) grid.smoothScrollToPosition(0)
                return@addOnGlobalFocusChangeListener
            }
            // 电视：焦点进了海报，筛选行收起，海报占满屏幕
            if (expanded) setExpanded(false)
            // 电视上焦点走到最后几张海报时也接着加载（遥控器移动焦点不一定触发滚动回调）
            if (holder.bindingAdapterPosition >= items.size - span * 2) more()
        }
        buildRows()
        setExpanded(false)
        reload()
    }

    /**
     * 电视上展开 / 收起筛选行（手机上一直展开）。收起时只留摘要按钮；展开时焦点放到选中的标签上：
     * 从海报按上来的放最下面一行，按摘要按钮的放第一行。
     */
    private fun setExpanded(show: Boolean, fromBelow: Boolean = false) {
        if (!isTv()) return
        expanded = show
        updateSummary()
        if (show) {
            rows.visibility = View.VISIBLE
            // 先把焦点挪到标签上，再藏摘要按钮，免得焦点掉到别处
            val row = rows.getChildAt(if (fromBelow) rows.childCount - 1 else 0)
            val group = (row as? HorizontalScrollView)?.getChildAt(0) as? ChipGroup
            // 这一行没有选中的（接口给的选项里没有当前值）就放第一个；焦点真挪过去了才藏摘要按钮，
            // 不然焦点没处落，会掉到海报上又把筛选收起来
            val target = group?.findViewById<View>(group.checkedChipId) ?: group?.getChildAt(0)
            if (target?.requestFocus() == true) summary.visibility = View.GONE
            // 展开后的高度要等这次布局完才知道：放得下一屏才滚回顶上，不然刚聚焦的那一行会被推出屏幕
            header.doOnNextLayout {
                if (header.height <= grid.height - grid.paddingTop - grid.paddingBottom) grid.smoothScrollToPosition(0)
            }
        } else {
            rows.visibility = View.GONE
            summary.visibility = View.VISIBLE
            // 收起只发生在焦点刚从筛选行进到第一排海报时：表头变矮后滚回顶上，让摘要按钮露出来
            grid.post { grid.smoothScrollToPosition(0) }
        }
    }

    /** 摘要按钮上写当前的条件：剧集 / 电影、各组选中的、排序。 */
    private fun updateSummary() {
        val parts = listOf(if (kind == "movie") "电影" else "剧集") +
            categories.map { selected[it.name] ?: it.options.first() } +
            listOfNotNull(sorts.firstOrNull { it.first == sort }?.second)
        summary.text = "筛选：" + parts.joinToString(" · ")
    }

    /** 一行一组筛选：电影 / 剧集，接口给的各组分类，排序。都是单选的标签，左右键横着走。 */
    private fun buildRows() {
        // 重建会删掉带焦点的标签：记下是哪一行，建好后把焦点放回那一行选中的标签上
        val focusedRow = (0 until rows.childCount).indexOfFirst { rows.getChildAt(it).hasFocus() }
        rows.removeAllViews()
        addRow(listOf("tv" to "剧集", "movie" to "电影"), kind) {
            kind = it
            selected.clear()
            categories = emptyList()
            sort = "T"
            buildRows()
            reload()
        }
        categories.forEach { c ->
            addRow(c.options.map { it to it }, selected[c.name] ?: c.options.first()) {
                selected[c.name] = it
                reload()
            }
        }
        if (sorts.isNotEmpty()) addRow(sorts, sort) {
            sort = it
            reload()
        }
        if (focusedRow >= 0) {
            val group = (rows.getChildAt(focusedRow.coerceAtMost(rows.childCount - 1)) as? HorizontalScrollView)?.getChildAt(0) as? ChipGroup
            group?.findViewById<View>(group.checkedChipId)?.requestFocus()
        }
    }

    private fun addRow(options: List<Pair<String, String>>, checked: String, onPick: (String) -> Unit) {
        val group = ChipGroup(this).apply {
            isSingleLine = true
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingVertical = 0
        }
        options.forEach { (value, label) ->
            group.addView(Chip(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 13f
                isCheckable = true
                isChecked = value == checked
                chipMinHeight = dp(34).toFloat()
                setOnClickListener { if (isChecked) onPick(value) }
            })
        }
        rows.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(group)
        })
    }

    private fun reload() {
        // 剧集默认看电视剧（不选「形式」时接口给的是推荐流，只有几条）
        if (kind == "tv" && selected[Browse.FORM].isNullOrEmpty()) selected[Browse.FORM] = "电视剧"
        updateSummary()
        loading?.cancel()
        items = emptyList()
        total = 0
        nextStart = 0
        end = false
        adapter.submitList(emptyList())
        load(0)
    }

    private fun more() {
        if (loading?.isActive == true || items.isEmpty() || end || nextStart >= total) return
        load(nextStart)
    }

    private fun load(start: Int) {
        status.text = "正在加载…"
        loading = lifecycleScope.launch {
            val page = Browse.page(kind, selected, sort, start)
            if (page == null) {
                status.text = if (start == 0) "没加载出来（可能没连上豆瓣），换个条件或稍后再试" else "下一页没加载出来，往下滑重试"
                // 状态行在表头里，翻到后面时看不见：后续页失败另外提示一下。每次滚动都会重试，连续失败只提示一次
                if (start > 0 && !failNoted) {
                    failNoted = true
                    Toast.makeText(this@BrowseActivity, "下一页没加载出来，往下滑重试", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            // 第一页带回这一类能选的分类和排序：第一次拿到时把筛选行补齐
            if (categories.isEmpty() && page.categories.isNotEmpty() || sorts.isEmpty() && page.sorts.isNotEmpty()) {
                categories = page.categories
                sorts = page.sorts
                buildRows()
                updateSummary()
            }
            failNoted = false
            total = page.total
            nextStart = start + page.raw
            end = page.raw == 0 // 空页：到底了，别再一滚就请求
            items = (items + page.items).distinctBy { it.title }
            android.util.Log.d("TVP", "browse $kind $selected from $start: ${page.items.size} items, ${items.size}/$total shown")
            adapter.submitList(items)
            status.text = if (items.isEmpty()) "这个条件下没有片子" else "共 ${total} 部，点一部在所有源里搜索"
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 转屏不重建页面（manifest 里接管了 configChanges），列数要跟着屏幕宽度变
        span = gridSpan()
        (grid.layoutManager as GridLayoutManager).spanCount = span
    }

    private fun open(item: Hot.Item) {
        val keyword = Cms.cleanTitle(item.title).replace(Regex("\\s*第[一二三四五六七八九十0-9]+季.*$"), "").ifBlank { item.title }
        startActivity(MainActivity.searchIntent(this, keyword))
    }
}

/** 网格的第一项：固定的一块表头（只有一个，不会被复用到别处）。 */
private class HeaderAdapter(private val header: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount() = 1
    override fun getItemViewType(position: Int) = R.layout.view_browse_header
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        (header.parent as? ViewGroup)?.removeView(header)
        return object : RecyclerView.ViewHolder(header) {}
    }
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
    // 表头只有一份 View：就算带着临时状态（标签的点按动画）也要回收进池子，不能让系统丢掉它再要一个新的
    override fun onFailedToRecycleView(holder: RecyclerView.ViewHolder) = true
}
