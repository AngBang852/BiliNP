package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.view.ViewGroup
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「装扮库」——**在线商城目录 + 离线索引**双数据源（2026-11-09 重写）。
 *
 * 用户原话：「现有的只能提取已知的，不知道的和新皮肤就提取不了了」——
 * 之前只靠 skin.db 快照，新皮肤必然缺失。现在改成：
 *
 * 1. **在线目录**（`SkinMall`）：翻商城 feed 拿全部 id + 名字，**新皮肤自动包含**；
 * 2. **离线索引**（`SkinIndex`）：skin.db 快照，带颜色和资源，供秒开；
 * 3. **纯数字输入**：直接按 id 在线抓详情并应用（连目录都不用）。
 *
 * 三个来源合并去重后一起搜索，选中即应用。
 */
internal object SkinLibraryAction {

    private const val TAG = "roam"
    private const val LIMIT = 40

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult("当前界面不可用，请重进设置页再试")
                return@post
            }
            showDialog(host, onResult)
        }
    }

    /** 合并三源：离线索引 + 在线目录（同 id 优先用索引里的名字）。 */
    private fun merged(ctx: Context): List<Pair<Long, String>> {
        val map = LinkedHashMap<Long, String>()
        for (item in SkinIndex.all(ctx)) map[item.id] = item.name
        for (e in SkinMall.cached()) if (!map.containsKey(e.id)) map[e.id] = e.name
        return map.map { it.key to it.value }
    }

    private fun showDialog(host: Activity, onResult: (String) -> Unit) {
        val density = host.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val input = EditText(host).apply {
            hint = "搜索装扮名，或直接输入 item_id"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val status = TextView(host).apply {
            textSize = 12f
            setPadding(0, dp(6), 0, dp(4))
            text = "正在准备目录…"
        }
        val list = ListView(host)
        root.addView(input, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(380)))

        var all: List<Pair<Long, String>> = emptyList()
        var shown: List<Pair<Long, String>> = emptyList()
        val adapter = ArrayAdapter<String>(host, android.R.layout.simple_list_item_1, ArrayList())
        list.adapter = adapter

        fun render(query: String) {
            val q = query.trim()
            // 纯数字 → 提供「在线抓取」这一条
            if (q.length >= 2 && q.all { it.isDigit() }) {
                shown = emptyList()
                adapter.clear()
                adapter.add("在线抓取 item_id=$q（联网）")
                adapter.notifyDataSetChanged()
                status.text = "点这一行 → 联网抓详情并应用"
                return
            }
            val lower = q.lowercase()
            shown = if (lower.isEmpty()) all.take(LIMIT)
            else all.filter { it.second.lowercase().contains(lower) }.take(LIMIT)
            adapter.clear()
            adapter.addAll(shown.map { it.second + "  #" + it.first })
            adapter.notifyDataSetChanged()
            status.text = when {
                all.isEmpty() -> "目录为空：点下方「刷新在线目录」"
                shown.isEmpty() -> "没有匹配（可直接输入 item_id 在线抓取）"
                else -> "共 " + all.size + " 套，显示 " + shown.size + " 套"
            }
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render(s?.toString().orEmpty())
        })

        val dialog = AlertDialog.Builder(host, dialogThemeOf(host))
            .setTitle("装扮索引")
            .setView(root)
            .setNeutralButton("刷新在线目录") { _, _ ->
                // 2026-11-09 实证：`mall/partition/item/list?part_id=6` 就是装扮主题类目，
                // 分页能一直翻（实测 200 页 3965 条零重复），比按 id 扫描高效得多。
                onResult("正在拉取商城目录（约 1 分钟）…")
                Thread {
                    val got = SkinMall.fetchCatalog(200) { pn, total ->
                        if (pn % 10 == 0) {
                            Handler(Looper.getMainLooper()).post {
                                status.text = "已拉取 $pn 页，累计 $total 套…"
                            }
                        }
                    }
                    SkinMall.merge(got)
                    Handler(Looper.getMainLooper()).post {
                        all = merged(host)
                        render(input.text.toString())
                        onResult("目录已更新：本次 " + got.size + " 套，目录共 " + SkinMall.count() + " 套")
                    }
                }.apply { isDaemon = true }.start()
            }
            .setNegativeButton("关闭", null)
            .create()

        list.setOnItemClickListener { _, _, position, _ ->
            val q = input.text.toString().trim()
            if (q.isNotEmpty() && q.all { it.isDigit() }) {
                dialog.dismiss()
                val id = q.toLongOrNull() ?: return@setOnItemClickListener
                onResult("正在联网抓取 item_id=$id …")
                Thread {
                    val msg = GarbCrawler.applyOnline(host, id)
                    Handler(Looper.getMainLooper()).post { onResult(msg) }
                }.apply { isDaemon = true }.start()
                return@setOnItemClickListener
            }
            val picked = shown.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onResult("正在应用「" + picked.second + "」…")
            Thread {
                // 优先用索引里带 properties 的条目（有颜色+整包地址）；
                // 只有 id+名字的条目（来自商城枚举）必须联网抓详情。
                val idx = SkinIndex.all(host).firstOrNull {
                    it.id == picked.first && it.props.optString("package_url").isNotEmpty()
                }
                val msg = if (idx != null) {
                    ThemeApplyFeature.applyFromProps(host, idx.id, idx.name, idx.props) { }
                } else {
                    GarbCrawler.applyOnline(host, picked.first)
                }
                Handler(Looper.getMainLooper()).post { onResult(msg) }
            }.apply { isDaemon = true }.start()
        }

        dialog.show()

        // 异步准备目录（离线索引立刻可用，在线目录后台补）
        Thread {
            all = merged(host)
            Handler(Looper.getMainLooper()).post {
                render(input.text.toString())
                Logger.i(TAG, "skin_library: ready total=" + all.size)
            }
        }.apply { isDaemon = true }.start()
    }

    /** 沿 ContextWrapper 上溯找 Activity。 */
    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
