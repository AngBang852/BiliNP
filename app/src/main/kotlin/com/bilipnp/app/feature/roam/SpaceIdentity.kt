package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * 用户空间页「昵称 / 签名」的**只读缓存**（2026-12-04）。
 *
 * ## 为什么需要它
 * 9.21 的用户空间页是 `LocalAuthorSpaceActivity`，**纯 Compose 渲染**，而且实测：
 *
 * - View 树里没有 `TextView`（`findTextViewAt` 返回 null）；
 * - `decorView.createAccessibilityNodeInfo()` 拿不到语义子树；
 * - `AndroidComposeView` 的语义节点也没暴露出来（真机日志 `tv=null textLen=null`）。
 *
 * 也就是说「按坐标取文本」这条路在这个页面上是死的。但昵称和签名**一定会经过网络**：
 * `/x/space/wbi/acc/info`（或旧版 `/x/v2/space`、`/x/web-interface/card`）的响应里
 * 就有 `data.name` / `data.sign`。本模块已有 okhttp 汇聚点（[SpaceJsonFeature]），
 * 顺手把这两个字段记下来即可 —— 不额外发请求、不改变响应内容。
 *
 * ## 边界（如实写明）
 * - 只缓存**最近一次**看到的空间页身份，[TTL_MS] 内有效，过期即失效；
 * - 拿不到就不编：两个字段都空时 [text] 返回 null，调用方不弹框；
 * - 弹框正文是「昵称 + 空行 + 签名」两段：长按落点无法精确区分（Compose 没有可
 *   查询的节点边界），给两段让用户自己选，符合「自由复制」的语义。
 */
internal object SpaceIdentity {

    /** 缓存有效期：10 分钟。空间页停留通常远小于这个量级。 */
    internal const val TTL_MS = 10 * 60 * 1000L

    @Volatile private var name: String? = null
    @Volatile private var sign: String? = null
    @Volatile private var stamp: Long = 0L

    /** 观察一次空间页接口响应体（不是空间页响应就原样忽略）。 */
    internal fun observe(body: String?, now: Long = System.currentTimeMillis()) {
        if (body.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(body)
            val data = json.optJSONObject("data") ?: run {
                com.bilipnp.app.core.util.Logger.d("roam", "space_identity: no data")
                return
            }
            // `/x/web-interface/card` 把用户信息放在 data.card 下；其余两个接口直接在 data 下。
            val holder = data.optJSONObject("card") ?: data
            val n = holder.optString("name").takeIf { it.isNotBlank() }
            val s = holder.optString("sign").takeIf { it.isNotBlank() }
            com.bilipnp.app.core.util.Logger.d(
                "roam",
                "space_identity: n=${n?.length ?: -1} s=${s?.length ?: -1} card=${data.has("card")}",
            )
            if (n == null && s == null) return
            if (n != null) name = n
            if (s != null) sign = s
            stamp = now
        }.onFailure {
            com.bilipnp.app.core.util.Logger.d(
                "roam",
                "space_identity: parse failed ${it.javaClass.simpleName}",
            )
        }
    }

    /** 是否还有效（[TTL_MS] 内）。 */
    internal fun fresh(now: Long = System.currentTimeMillis()): Boolean =
        stamp > 0L && now - stamp <= TTL_MS

    /**
     * 弹框正文：昵称 + 空行 + 签名；只有一段就只给一段；都过期/为空返回 null。
     */
    internal fun text(now: Long = System.currentTimeMillis()): String? {
        if (!fresh(now)) return null
        val parts = listOfNotNull(
            name?.takeIf { it.isNotBlank() },
            sign?.takeIf { it.isNotBlank() },
        )
        return parts.joinToString("\n\n").takeIf { it.isNotBlank() }
    }

    /** 清空（测试与退出空间页时用）。 */
    internal fun clear() {
        name = null
        sign = null
        stamp = 0L
    }
}
