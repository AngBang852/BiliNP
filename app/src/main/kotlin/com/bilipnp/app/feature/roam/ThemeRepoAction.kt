package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.picker.ThemeFilePicker
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 主题相关的动作层（2026-11-08 汇总）：
 *
 * [prompt]        从 bilibili-skin 仓库挑一个官方装扮
 * [promptLibrary] 我的主题：切换 / 删除（**应用只在这里做**）
 * [promptGarb]    按 item_id / 装扮链接抓取（免登录接口）
 *
 * 导入（粘贴/选文件）只负责入库，不再在菜单上回显数据。
 */
internal object ThemeRepoAction {

    /** 仓库列表 → 选中 → 下载 → 入库 → 应用。 */
    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx)
        if (host == null) {
            onResult("当前界面不可用，请重进设置页")
            return
        }
        onResult("正在读取主题列表…")
        Thread({
            val names = ThemeRepo.list()
            Handler(Looper.getMainLooper()).post {
                if (names.isEmpty()) {
                    onResult("读不到主题列表（网络或仓库不可达）")
                    return@post
                }
                runCatching {
                    val labels = names.toTypedArray()
                    AlertDialog.Builder(host, dialogThemeOf(host))
                        .setTitle("选择主题（" + names.size + "）")
                        .setItems(labels) { _, which -> pick(host, names[which], onResult) }
                        .setNegativeButton("取消", null)
                        .show()
                }.onFailure {
                    Logger.w("roam", "theme_repo dialog: " + it.javaClass.simpleName)
                    onResult("打开列表失败：" + it.javaClass.simpleName)
                }
            }
        }, "theme-repo-list").apply { isDaemon = true }.start()
    }

    private fun pick(host: Activity, name: String, onResult: (String) -> Unit) {
        onResult("正在下载「" + name + "」…")
        Thread({
            val body = ThemeRepo.fetchTheme(name)
            Handler(Looper.getMainLooper()).post {
                if (body == null) {
                    onResult("下载失败：" + name)
                    return@post
                }
                // JSON 里没有 name 时用目录名兜底，避免出现「未命名」
                val saved = ThemeLibrary.save(body, name)
                if (saved == null) {
                    onResult("主题解析失败：" + name)
                    return@post
                }
                val item = ThemeLibrary.items().firstOrNull { it.name == saved }
                if (item == null) {
                    onResult("已保存「$saved」")
                } else {
                    ThemeApplyFeature.apply(host, item.json) { msg ->
                        Handler(Looper.getMainLooper()).post { onResult(msg) }
                    }
                }
            }
        }, "theme-repo-fetch").apply { isDaemon = true }.start()
    }

    /**
     * 拉取一份仓库主题并应用（子页用；同步返回，调用方自己开线程）。
     */
    fun applyFromRepo(ctx: Context, name: String): String {
        val body = ThemeRepo.fetchTheme(name) ?: return "下载失败：$name"
        val saved = ThemeLibrary.save(body, name) ?: return "主题解析失败：$name"
        val item = ThemeLibrary.items().firstOrNull { it.name == saved }
            ?: return "已保存「$saved」"
        // 同步应用：从入库的 user_equip 里取 properties，走 applyFromProps（有 zip 走 zip）
        val eq = runCatching {
            val root = org.json.JSONObject(item.json)
            root.optJSONObject("user_equip") ?: root
        }.getOrNull() ?: return "已保存「$saved」（配置解析失败）"
        val id = eq.optLong("id", eq.optLong("item_id", 0L))
        val props = eq.optJSONObject("properties") ?: eq.optJSONObject("data")
        if (id <= 0L || props == null) return "已保存「$saved」（缺少 id/properties）"
        return ThemeApplyFeature.applyFromProps(ctx, id, saved, props) { }
    }

    /**
     * 按 item_id 应用一份装扮（本地装扮库子页用）。
     *
     * 优先用离线索引里带 `package_url` 的条目（走 zip），否则联网抓详情。
     */
    fun applyById(ctx: Context, id: Long, name: String): String {
        val idx = SkinIndex.all(ctx).firstOrNull {
            it.id == id && it.props.optString("package_url").isNotEmpty()
        }
        return if (idx != null) {
            ThemeApplyFeature.applyFromProps(ctx, idx.id, idx.name, idx.props) { }
        } else {
            GarbCrawler.applyOnline(ctx, id)
        }
    }

    /**
     * 「选文件」导入：挑一份 JSON 读进粘贴框（不立刻应用）。
     *
     * 与对话框版的 [pickFile] 等价，但这里没有 EditText 可填 —— 直接写进
     * `roam.import_text` 键，子页重绘后就能看到内容。
     */
    fun promptImportFile(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx) ?: run { onResult("当前界面不可用，请重进设置页"); return }
        runCatching {
            ThemeFilePicker.request(host) { text ->
                Handler(Looper.getMainLooper()).post {
                    if (text == null) {
                        onResult("没有选到文件（取消或读取失败）")
                        return@post
                    }
                    Prefs.putLocal("roam.import_text", text)
                    onResult("已读入文件（" + text.length + " 字符），点「导入」生效")
                }
            }
        }.onFailure { onResult("打开文件选择器失败：" + it.javaClass.simpleName) }
    }

    /**
     * 「导入 zip」：挑一份**装扮 zip** 纯离线导入（2026-12-25）。
     *
     * 与 [promptImportFile]（读 JSON 文本）并列：
     * - JSON 路径：导入后应用时仍要从 `package_url` 下载资源包；
     * - zip 路径：资源就在包里，全程不联网。
     */
    fun promptImportZip(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx) ?: run { onResult("当前界面不可用，请重进设置页"); return }
        runCatching {
            ThemeFilePicker.requestZip(host) { bytes, name ->
                if (bytes == null) {
                    onResult("没有选到 zip（取消或读取失败）")
                    return@requestZip
                }
                ThemeApplyFeature.applyFromLocalZip(host, bytes, name) { msg -> onResult(msg) }
            }
        }.onFailure { onResult("打开文件选择器失败：" + it.javaClass.simpleName) }
    }

    /** 我的主题：点一条应用，或进删除列表。 */
    fun promptLibrary(ctx: Context, onResult: (String) -> Unit) {        val host = resolveActivity(ctx) ?: run { onResult("当前界面不可用，请重进设置页"); return }
        val items = ThemeLibrary.items()
        if (items.isEmpty()) {
            onResult("主题库是空的：先从仓库选择或选文件导入")
            return
        }
        val cur = ThemeLibrary.currentName(ctx)
        val labels = items.map { (if (it.name == cur) "● " else "○ ") + it.name }.toTypedArray()
        runCatching {
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle("本地装扮（" + items.size + "）")
                .setItems(labels) { _, which ->
                    val item = items[which]
                    onResult("正在应用「" + item.name + "」（下载资源包）…")
                    ThemeApplyFeature.apply(host, item.json) { msg ->
                        Handler(Looper.getMainLooper()).post { onResult(msg) }
                    }
                }
                .setNeutralButton("删除…") { _, _ -> promptDelete(host, onResult) }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            Logger.w("roam", "theme lib dialog: " + it.javaClass.simpleName)
            onResult("打开主题库失败：" + it.javaClass.simpleName)
        }
    }

    private fun promptDelete(host: Activity, onResult: (String) -> Unit) {
        val items = ThemeLibrary.items()
        if (items.isEmpty()) {
            onResult("主题库是空的")
            return
        }
        val labels = items.map { it.name }.toTypedArray()
        runCatching {
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle("删除主题")
                .setItems(labels) { _, which ->
                    val item = items[which]
                    onResult(if (ThemeLibrary.delete(item)) "已删除「${item.name}」" else "删除失败")
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure { onResult("打开失败：" + it.javaClass.simpleName) }
    }

    /** 爬取官方装扮：填 item_id 或链接（可多个），抓取后入库并应用第一个。 */
    fun promptGarb(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx) ?: run { onResult("当前界面不可用，请重进设置页"); return }
        runCatching {
            val input = EditText(host).apply {
                hint = "装扮 item_id 或链接，可多个"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 3
                maxLines = 6
            }
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle("爬取官方装扮")
                .setMessage("填 item_id（或装扮页链接），可一次多个。抓取后自动入库并应用第一个。")
                .setView(input)
                .setPositiveButton("抓取") { _, _ ->
                    val ids = GarbCrawler.extractIds(input.text?.toString().orEmpty())
                    if (ids.isEmpty()) {
                        onResult("没识别到 item_id")
                    } else {
                        onResult("正在抓取 " + ids.size + " 个装扮…")
                        Thread({
                            val names = GarbCrawler.crawl(ids)
                            Handler(Looper.getMainLooper()).post {
                                if (names.isEmpty()) {
                                    onResult("抓取失败（item_id 不存在或接口不可达）")
                                } else {
                                    val first = ThemeLibrary.items().firstOrNull { it.name == names[0] }
                                    if (first == null) {
                                        onResult("已抓取 " + names.size + " 个：" + names.joinToString("、").take(60))
                                    } else {
                                        ThemeApplyFeature.apply(host, first.json) { msg ->
                                            Handler(Looper.getMainLooper()).post {
                                                onResult("已抓取 " + names.size + " 个：" +
                                                    names.joinToString("、").take(60) + "；" + msg)
                                            }
                                        }
                                    }
                                }
                            }
                        }, "garb-crawl").apply { isDaemon = true }.start()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            Logger.w("roam", "garb dialog: " + it.javaClass.simpleName)
            onResult("打开失败：" + it.javaClass.simpleName)
        }
    }

    /**
     * 从剪贴板抓取（2026-11-08，替代「装扮页按钮」的可用方案）。
     *
     * 装扮详情页是 h5，页面里的「分享」会给一条带 `item_id` 的链接。
     * 用户复制链接后点这里，自动读剪贴板 → 提取 id → 抓取入库 → 应用。
     */
    fun promptClipboard(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx) ?: run { onResult("当前界面不可用，请重进设置页"); return }
        val text = runCatching {
            val cm = host.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }.getOrDefault("")
        val ids = GarbCrawler.extractIds(text)
        if (ids.isEmpty()) {
            onResult("剪贴板里没有装扮链接（先在装扮页点分享→复制链接）")
            return
        }
        onResult("正在抓取 " + ids.size + " 个装扮…")
        Thread({
            val names = GarbCrawler.crawl(ids)
            Handler(Looper.getMainLooper()).post {
                if (names.isEmpty()) {
                    onResult("抓取失败（item_id 不存在或接口不可达）")
                    return@post
                }
                val first = ThemeLibrary.items().firstOrNull { it.name == names[0] }
                if (first == null) {
                    onResult("已抓取：" + names.joinToString("、").take(60))
                } else {
                    ThemeApplyFeature.apply(host, first.json) { msg ->
                        Handler(Looper.getMainLooper()).post { onResult(msg) }
                    }
                }
            }
        }, "garb-clip").apply { isDaemon = true }.start()
    }

    private fun resolveActivity(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
