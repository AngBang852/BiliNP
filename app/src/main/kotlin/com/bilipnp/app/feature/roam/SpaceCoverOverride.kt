package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * **本地空间头图**（2026-11-12 用户：
 * 「应用到空间头图这个没生效，原本要开大会员才能自定义头图，
 *   就做本地自定义头图就行，别人看还是原来的，自己看是要已经改了的」）。
 *
 * ## 为什么以前不生效
 *
 * 旧实现写 `suit_items.space_bg` —— 那是**服务端**字段，只有真买了大会员才渲染。
 * 本地写进去，宿主只是把它当"已装备的装扮部件"，实际出图仍然走 `/x/v2/space` 的 URL。
 *
 * ## 现在怎么做
 *
 * 完全不碰服务端：在 `/x/v2/space` 的响应里，把**这台设备要渲染的头图 URL**
 * 替换成本地文件（`file://…/space_bg.img`）。
 *
 * - 只改本进程收到的 JSON ⇒ 别人看还是原图，自己看是改过的；
 * - 服务端数据一个字节都没动；
 * - 失败（没开/没文件/解析不了）时原样放行。
 */
internal object SpaceCoverOverride {

    private const val TAG = "roam"

    /** 开关 + 本地文件路径（宿主进程内）。 */
    const val K_ON = "roam.space_bg_local_on"
    const val K_FILE = "roam.space_bg_local_file"

    /** 字段名里出现这些词、且值以 http 开头，才认为是「头图」。 */
    private val URL_KEYS = arrayOf(
        "cover", "header", "banner", "space", "image", "img_url", "back",
        // 新版空间资料接口的头图字段叫 top_photo（`/x/space/wbi/acc/info`）
        "top_photo", "photo",
        // `/x/web-interface/card` 的 `data.space.s_img / l_img`（小图 / 大图）
        "s_img", "l_img",
    )

    /** 这些键绝不能动（头像 / 图标 / 背景色）—— 换了就是「头像被换掉」。 */
    private val BLOCK_KEYS = arrayOf("face", "avatar", "portrait", "icon", "color", "bg_color")

    /** 本地文件存在时返回 `file://` URL，否则 null。 */
    internal fun localUrl(): String? {
        if (!Prefs.bool(K_ON)) return null
        val path = Prefs.string(K_FILE)
        if (path.isBlank()) return null
        val f = File(path)
        if (!f.isFile || f.length() == 0L) return null
        return "file://" + f.absolutePath
    }

    /** 开关 + 文件都就绪（决定 `/x/v2/space` 改写钩子要不要挂）。 */
    fun enabled(): Boolean = localUrl() != null

    /** 递归替换 `data` 里的头图 URL；有改动返回 true。 */
    internal fun apply(data: JSONObject): Boolean {
        val local = localUrl() ?: return false
        var changed = false
        // ★ 显式命中旧空间接口的结构：`data.images.img_url`（7.4.0 空间页头图）。
        //   通用 walk 的键名白名单命中不了 `img_url` 这种写法，所以先按结构点掉。
        data.optJSONObject("images")?.let { imgs ->
            for (k in imgs.keys().asSequence().toList()) {
                val v = imgs.optString(k)
                if (v.startsWith("http") && looksLikeImage(v)) {
                    imgs.put(k, local)
                    changed = true
                }
            }
        }
        // `data.space.s_img / l_img`（`/x/web-interface/card` 实测结构，2026-11-13）
        data.optJSONObject("space")?.let { sp ->
            for (k in listOf("s_img", "l_img", "cover", "img")) {
                val v = sp.optString(k)
                if (v.startsWith("http") && looksLikeImage(v)) {
                    sp.put(k, local)
                    changed = true
                }
            }
        }
        runCatching { walk(data, local, 0) { changed = true } }
        if (changed) Logger.i(TAG, "space_cover: served local header for this device")
        return changed
    }

    private fun walk(node: Any?, local: String, depth: Int, onHit: () -> Unit) {
        if (depth > 4) return
        when (node) {
            is JSONObject -> {
                for (key in node.keys().asSequence().toList()) {
                    val v = node.opt(key)
                    if (v is String && looksLikeHeaderUrl(key, v)) {
                        node.put(key, local)
                        onHit()
                    } else {
                        walk(v, local, depth + 1, onHit)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val v = node.opt(i)
                    if (v is String && v.startsWith("http") && looksLikeImage(v)) {
                        node.put(i, local)
                        onHit()
                    } else {
                        walk(v, local, depth + 1, onHit)
                    }
                }
            }
        }
    }

    private fun looksLikeHeaderUrl(key: String, value: String): Boolean {
        if (!value.startsWith("http")) return false
        if (!looksLikeImage(value)) return false
        val k = key.lowercase()
        if (BLOCK_KEYS.any { k.contains(it) }) return false
        return URL_KEYS.any { k.contains(it) }
    }

    private fun looksLikeImage(url: String): Boolean {
        val u = url.substringBefore('?').lowercase()
        return u.endsWith(".jpg") || u.endsWith(".jpeg") || u.endsWith(".png") ||
            u.endsWith(".webp") || u.endsWith(".gif")
    }
}