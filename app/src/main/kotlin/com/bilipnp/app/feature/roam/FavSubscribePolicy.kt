package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「禁止自动订阅合集」的纯逻辑（批次28）。
 *
 * 上游 `patches/SettingsTransfer.kt` 是编译期注入：
 * `fun shouldAutoSubscribe(original: Boolean): Boolean = if (Settings.DisableAutoSubscribe()) false else original`，
 * 由 patcher 把宿主"收藏时是否自动订阅合集"的判定切成这个空桩。
 *
 * 7.4.0 没有这个静态调用的运行期落点（`str "shouldAutoSubscribe"` 0 hit），
 * 但**收藏请求本身**在运行期可见：`POST /x/v2/fav/video/add`（classes6.dex 有该字符串），
 * 请求体是 `application/x-www-form-urlencoded`，其中 `subscribe=1` 就是"顺带订阅"。
 * 因此本模块改在请求侧把该字段改成 `0`，语义等价于上游"判定为 false"。
 *
 * 半装边界（如实写进 [versionNote]）：
 * - 只拦视频收藏这一条请求；合集页/追番订阅等其它入口不拦；
 * - 只认表单体与 JSON 两种形状，其它形状原样放行。
 */
internal object FavSubscribePolicy {

    const val SITE = 118
    const val SIG = "roam.no_auto_subscribe(okhttp /x/v2/fav/video/add body rewrite)"

    const val KEY = Prefs.K_ROAM_NO_AUTO_SUBSCRIBE

    /** 收藏视频请求路径。7.4.0 用的是 `POST /x/v2/fav/video/add`（classes6.dex 有该字符串）。 */
    const val PATH_FAV_ADD = "/x/v2/fav/video/add"

    const val FIELD = "subscribe"
    const val OFF_VALUE = "0"

    fun isFavAdd(path: String?): Boolean = path.orEmpty().contains(PATH_FAV_ADD)

    /**
     * 把请求体里的 `subscribe=1` 改成 `0`；返回 null 表示"不用改"（没这个字段 / 本来就是 0 / 形状不认）。
     *
     * 表单：`aid=1&subscribe=1&csrf=x` → `aid=1&subscribe=0&csrf=x`
     * JSON：`{"aid":1,"subscribe":1}` → `{"aid":1,"subscribe":0}`
     */
    fun rewrite(body: String?): String? {
        val raw = body ?: return null
        if (raw.isEmpty()) return null
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) return rewriteJson(raw)
        return rewriteForm(raw)
    }

    private fun rewriteForm(raw: String): String? {
        var changed = false
        val parts = raw.split('&').map { pair ->
            val at = pair.indexOf('=')
            if (at < 0) return@map pair
            val name = pair.substring(0, at)
            val value = pair.substring(at + 1)
            if (name == FIELD && value.isNotEmpty() && value != OFF_VALUE) {
                changed = true
                "$name=$OFF_VALUE"
            } else {
                pair
            }
        }
        return if (changed) parts.joinToString("&") else null
    }

    private fun rewriteJson(raw: String): String? {
        val regex = Regex("\"$FIELD\"\\s*:\\s*\"?([^,}\\s\"]+)\"?")
        val match = regex.find(raw) ?: return null
        val value = match.groupValues[1]
        if (value == OFF_VALUE || value == "false" || value == "0") return null
        return raw.replaceRange(match.range, "\"$FIELD\":$OFF_VALUE")
    }

    /** 请求体里是否出现过该字段（`rewrite` 的判据辅助，测试与状态行都用）。 */
    fun hasField(body: String?): Boolean {
        val raw = body ?: return false
        return raw.contains("$FIELD=") || raw.contains("\"$FIELD\"")
    }

    fun describe(enabled: Boolean): String = when {
        !enabled -> "off"
        else -> "fav/video/add subscribe -> 0"
    }

    fun versionNote(): String =
        "上游是编译期注入 shouldAutoSubscribe(original)=false；7.4.0 无该静态调用，本模块改拦收藏请求体，" +
            "把 subscribe 置 0（只覆盖视频收藏这一条请求，合集页/追番入口不拦）。"

    val KEYS: List<String> = listOf(KEY)
}
