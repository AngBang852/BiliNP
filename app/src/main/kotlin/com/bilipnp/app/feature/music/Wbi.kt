package com.bilipnp.app.feature.music

import java.net.URLEncoder
import java.security.MessageDigest

/**
 * B 站 WBI 签名（纯逻辑，JVM 单测守护）。
 *
 * 算法与 2026-12-12 音乐探针一致（探针源码见 `docs/回退/20261212-music-probe/MusicProbe.kt`）：
 * 1. `/x/web-interface/nav` 的 `wbi_img.img_url/sub_url` 取文件名（去路径与扩展名）；
 * 2. 拼接后按 [MIXIN_TAB] 重排取前 32 位 = mixinKey；
 * 3. 参数加 `wts`（秒）→ 按 key 排序 → URL 编码 → `MD5(query + mixinKey)` = `w_rid`。
 *
 * 已知测试向量（bilibili-API-collect 文档示例）：
 * imgKey=7cd084941338484aae1ad9425b84077c, subKey=4932caff0ff746eab6f01bf08b70ac45
 * → mixinKey=ea1db124af3c7062474693fa704f4ff8；
 * params={foo:114, bar:514, zab:1919810}, wts=1702204169
 * → w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4。
 */
internal object Wbi {

    private val MIXIN_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19,
        29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    /** 从 `https://.../bf7afb...png` 这样的 URL 取文件名（不含扩展名）。 */
    fun keyFromUrl(url: String): String =
        url.substringAfterLast('/').substringBefore('.')

    fun mixinKey(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        val sb = StringBuilder()
        for (index in MIXIN_TAB) if (index < raw.length) sb.append(raw[index])
        return sb.take(32).toString()
    }

    /** 返回 `key=value&...&wts=...&w_rid=...`（已按 key 排序）。 */
    fun sign(
        params: Map<String, String>,
        mixinKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val wts = (nowMs / 1000).toString()
        val all = LinkedHashMap(params)
        all["wts"] = wts
        val query = all.entries.sortedBy { it.key }
            .joinToString("&") { "${it.key}=${encode(it.value)}" }
        val wRid = md5(query + mixinKey)
        return "$query&w_rid=$wRid"
    }

    /** B 站 WBI 要求的编码：空格 `%20`、`*` `%2A`、`~` 还原。 */
    fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    fun md5(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
