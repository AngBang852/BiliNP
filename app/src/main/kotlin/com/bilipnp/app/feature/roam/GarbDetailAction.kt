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
import com.bilipnp.app.core.util.dialogThemeOf
import org.json.JSONObject

/**
 * **装扮详情面板**（2026-11-09 用户：「点击一个皮肤要能显示所有相关的这些，
 * 我可以单独应用皮肤、头像挂件等，值得保存的加额外保存按钮」）。
 *
 * 输入 item_id → 拉详情 → 列出这套装扮的全部部件，每个部件一行：
 * ```
 * 标题        状态/说明         [应用]  [保存]
 * ```
 * 各类部件的处理方式：
 *
 * | 类别 | 应用 | 保存 |
 * |---|---|---|
 * | skin（主题） | ✅ 走 Garb 五层钩子 | ✅ 封面 |
 * | pendant（头像挂件） | ✅ 新钩 `PendantAvatarFrameLayout#w` | ❌ |
 * | loading（开屏/加载图） | ✅ 写启动图配置 | ✅ |
 * | space_bg（空间背景） | ❌ 宿主走空间接口，未接 | ✅ |
 * | emoji_package（表情包） | ❌ 表情面板独立链路，未接 | ✅ |
 * | card / card_bg（动态卡片/卡背） | ❌ 未接 | ✅ |
 * | thumbup（点赞动效） | ❌ 未接 | ✅ |
 * | play_icon（进度条图标） | ❌ 未接 | ❌ |
 *
 * 未接的部件如实标注「暂未接通」，不假装能用。
 */
internal object GarbDetailAction {

    private const val TAG = "roam"

    /** 值得存相册的类别（用户点名：表情、收藏集、空间背景、主题封面）。 */
    private val SAVE_CATS = setOf("emoji_package", "emoji", "card", "card_bg", "space_bg", "skin")

    /** 能单独应用的类别。 */
    private val APPLY_CATS = setOf("skin", "pendant", "loading")

    private val CAT_LABEL = mapOf(
        "skin" to "主题皮肤",
        "pendant" to "头像挂件",
        "space_bg" to "空间背景",
        "emoji_package" to "表情包",
        "emoji" to "表情",
        "card" to "动态卡片",
        "card_bg" to "评论背景",
        "thumbup" to "点赞效果",
        "loading" to "开屏/加载动画",
        "play_icon" to "播放进度条图标",
    )

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult("当前界面不可用，请重进设置页再试")
                return@post
            }
            val input = EditText(host).apply {
                hint = "装扮 item_id（例如 40834）"
                inputType = InputType.TYPE_CLASS_NUMBER
                setSingleLine(true)
            }
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle("装扮详情")
                .setMessage("填 item_id → 列出这套装扮的全部部件，可单独应用或保存。")
                .setView(input)
                .setPositiveButton("打开") { _, _ ->
                    val ids = GarbCrawler.extractIds(input.text.toString())
                    val id = ids.firstOrNull()
                    if (id == null) {
                        onResult("没识别到 item_id")
                        return@setPositiveButton
                    }
                    onResult("正在抓取 item_id=$id …")
                    Thread {
                        val detail = GarbCrawler.fetchDetail(id)
                        Handler(Looper.getMainLooper()).post {
                            if (detail == null) onResult("抓取失败：item_id 不存在或接口限流")
                            else showDetail(host, id, detail, onResult)
                        }
                    }.apply { isDaemon = true }.start()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun showDetail(
        host: Activity,
        itemId: Long,
        detail: JSONObject,
        onResult: (String) -> Unit,
    ) {
        val items = detail.optJSONObject("suit_items")
        val cats = ArrayList<String>()
        if (items != null) {
            val it = items.keys()
            while (it.hasNext()) {
                val k = it.next()
                val arr = items.optJSONArray(k)
                if (arr != null && arr.length() > 0) cats.add(k)
            }
        }
        if (cats.isEmpty()) {
            onResult("这套没有可用的部件数据")
            return
        }
        val name = detail.optString("name", "item_$itemId")
        val labels = cats.map { cat ->
            val n = items?.optJSONArray(cat)?.length() ?: 0
            val label = CAT_LABEL[cat] ?: cat
            val tag = when {
                cat in APPLY_CATS && cat in SAVE_CATS -> "可应用/可保存"
                cat in APPLY_CATS -> "可应用"
                cat in SAVE_CATS -> "可保存"
                else -> "仅可下载"
            }
            "$label（$n 项）· $tag"
        }.toTypedArray()

        AlertDialog.Builder(host, dialogThemeOf(host))
            .setTitle(name)
            .setItems(labels) { _, which ->
                val cat = cats[which]
                handleCategory(host, itemId, detail, cat, onResult)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun handleCategory(
        host: Activity,
        itemId: Long,
        detail: JSONObject,
        cat: String,
        onResult: (String) -> Unit,
    ) {
        val canApply = cat in APPLY_CATS
        val canSave = cat in SAVE_CATS
        val label = CAT_LABEL[cat] ?: cat
        val actions = ArrayList<String>()
        if (canApply) actions.add("应用「$label」")
        if (canSave) actions.add("保存「$label」到相册")
        actions.add("取消")

        AlertDialog.Builder(host, dialogThemeOf(host))
            .setTitle(label)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "取消" -> Unit
                    else -> {
                        val isApply = actions[which].startsWith("应用")
                        onResult(if (isApply) "正在应用「$label」…" else "正在保存「$label」…")
                        Thread {
                            val msg = if (isApply) applyCategory(host, itemId, detail, cat)
                            else saveCategory(host, itemId, detail, cat)
                            Handler(Looper.getMainLooper()).post { onResult(msg) }
                        }.apply { isDaemon = true }.start()
                    }
                }
            }
            .setNegativeButton(null, null)
            .show()
    }

    /** 单独应用某一类部件。 */
    private fun applyCategory(
        host: Activity,
        itemId: Long,
        detail: JSONObject,
        cat: String,
    ): String {
        val name = detail.optString("name", "item_$itemId")
        return when (cat) {
            "skin" -> {
                val props = detail.optJSONObject("suit_items")
                    ?.optJSONArray("skin")?.optJSONObject(0)
                    ?.optJSONObject("properties")
                if (props == null) "这套没有主题皮肤数据"
                else ThemeApplyFeature.applyFromProps(host, itemId, name, props) { }
            }
            "pendant" -> {
                val url = PendantFeature.pendantUrlOf(detail)
                if (url == null) {
                    "这套没有头像挂件图"
                } else {
                    Prefs.putLocal(PendantFeature.K_PENDANT_URL, url)
                    Prefs.putLocal(PendantFeature.K_PENDANT_ON, true)
                    Logger.i(TAG, "detail: pendant applied id=$itemId")
                    "已设置头像挂件「$name」，回到页面即生效"
                }
            }
            "loading" -> {
                val props = detail.optJSONObject("suit_items")
                    ?.optJSONArray("loading")?.optJSONObject(0)
                    ?.optJSONObject("properties")
                val url = props?.optString("loading_url", "")
                    ?.takeIf { it.startsWith("http") }
                    ?: props?.optString("image_preview_small", "")
                        ?.takeIf { it.startsWith("http") }
                if (url == null) "这套没有开屏图"
                else {
                    Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, url)
                    Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
                    "已设为启动图「$name」，重启哔哩哔哩生效"
                }
            }
            else -> "「" + (CAT_LABEL[cat] ?: cat) + "」暂未接通应用"
        }
    }

    /** 只把这一类图片存相册。 */
    private fun saveCategory(
        host: Activity,
        itemId: Long,
        detail: JSONObject,
        cat: String,
    ): String {
        val arr = detail.optJSONObject("suit_items")?.optJSONArray(cat)
        if (arr == null || arr.length() == 0) return "这一类没有图片"
        val urls = ArrayList<String>()
        val name = detail.optString("name", "item_$itemId")
        for (i in 0 until arr.length()) {
            val props = arr.optJSONObject(i)?.optJSONObject("properties") ?: continue
            val keys = props.keys()
            while (keys.hasNext()) {
                val v = props.optString(keys.next())
                if (v.startsWith("http") && (
                        v.endsWith(".png") || v.endsWith(".jpg") || v.endsWith(".jpeg") ||
                            v.endsWith(".webp") || v.endsWith(".gif")
                        )
                ) {
                    urls.add(v)
                }
            }
        }
        if (urls.isEmpty()) return "这一类没有可保存的图片"
        val n = SkinAssets.saveImagesToGallery(
            host, name,
            urls.mapIndexed { i, u -> "$${i}_" + u.substringAfterLast('/') to u },
        )
        Logger.i(TAG, "detail: saved cat=$cat n=$n")
        return "已保存 $n 张「" + (CAT_LABEL[cat] ?: cat) + "」到相册"
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
