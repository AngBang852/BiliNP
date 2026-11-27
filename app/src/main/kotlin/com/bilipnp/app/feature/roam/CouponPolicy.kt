package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject

/**
 * 「自动领取卡券及经验」的纯逻辑（批次25）。
 *
 * 上游 `patches/main/CouponAutoReceiver.kt`：宿主启动 2s 后 `check()`，逐个调
 * `x/vip/privilege/my`（查券）→ `x/vip/privilege/receive`（领券，`type` ≤ 7 且未领且 `vipType > 0`）
 * → `x/vip/experience/add`（大会员每日经验）→ `x/share/finish`（分享经验，`access_key` + appkey 签名）。
 *
 * **与上游的差异（如实半装）**：
 * - 上游用宿主自己的 `SESSDATA` / `bili_jct` Cookie；本模块拿不到宿主的 Cookie 存储，
 *   改用既有「复制 access_key」功能抓到的**访问密钥**（`roam.access_key`）走 `access_key=` 参数；
 * - 因此未抓过 access_key 时整项静默跳过，也不会去做需要 `csrf` 的额外校验；
 * - 分享经验那条的 appkey 签名走宿主 `com.bilibili.nativelibrary.LibBili#signQuery`（见 [AppSigner]）。
 */
internal object CouponPolicy {

    const val SITE = 115
    const val SIG = "roam.auto_coupon(self http vip/privilege + share/finish)"

    const val KEY = Prefs.K_ROAM_AUTO_COUPON
    const val ACCESS_KEY = Prefs.K_ROAM_ACCESS_KEY

    const val INFO_URL = "https://api.bilibili.com/x/vip/privilege/my"
    const val RECEIVE_URL = "https://api.bilibili.com/x/vip/privilege/receive"
    const val EXPERIENCE_URL = "https://api.bilibili.com/x/vip/experience/add"
    const val SHARE_URL = "https://api.bilibili.com/x/share/finish"

    const val PARAM_ACCESS_KEY = "access_key"
    const val PARAM_TYPE = "type"

    /** 券的类型上限（上游 `item.type <= 7`）。 */
    const val COUPON_TYPE_MAX = 7

    /** 大会员每日经验的类型（上游 `item.type == 9`）。 */
    const val EXPERIENCE_TYPE = 9

    /** 分享经验用的示例稿件 aid（上游写死 `170001`）。 */
    const val SHARE_OID = "170001"

    /** 上游从这组 cid 里随机取一个。 */
    val SHARE_CIDS = arrayOf(
        "279786", "275431", "279787", "280467", "280468",
        "280469", "274491", "267410", "267714", "270380",
    )

    /** 宿主启动后等一会儿再发（上游 `Utils.async(2000L, ...)`）。 */
    const val START_DELAY_MS = 2_000L

    fun isOn(): Boolean = Prefs.bool(KEY, false)

    fun accessKey(): String = Prefs.string(ACCESS_KEY).trim()

    /**
     * 把 `access_key` 拼到查询串上。
     *
     * 上游用 Cookie 头，本模块没有 Cookie ⇒ 用平台通用的 `access_key` 参数；
     * 没有密钥时返回 null（调用方直接跳过，别发出无身份的请求）。
     */
    fun withAccessKey(url: String, accessKey: String): String? {
        val key = accessKey.trim()
        if (key.isEmpty()) return null
        val sep = if (url.contains('?')) '&' else '?'
        return "$url$sep$PARAM_ACCESS_KEY=$key"
    }

    /** 待领取的券类型：`type <= 7`、`state != 1`、`vipType > 0`（逐字照抄上游判定顺序）。 */
    fun couponTypes(info: String?): List<Int> {
        val list = list(info) ?: return emptyList()
        val out = ArrayList<Int>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val type = item.optInt("type", -1)
            val state = item.optInt("state", -1)
            val vipType = item.optInt("vip_type", item.optInt("vipType", 0))
            if (type in 0..COUPON_TYPE_MAX && state != 1 && vipType > 0) out.add(type)
        }
        return out
    }

    /** 是否需要领「大会员每日经验」：`type == 9`、`state == 0`、`vipType > 0`。 */
    fun needExperience(info: String?): Boolean {
        val list = list(info) ?: return false
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optInt("type", -1) != EXPERIENCE_TYPE) continue
            val state = item.optInt("state", -1)
            val vipType = item.optInt("vip_type", item.optInt("vipType", 0))
            if (state == 0 && vipType > 0) return true
        }
        return false
    }

    /** `{"code":0,...}` 判成功；解析失败一律 false。 */
    fun isOk(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return runCatching { JSONObject(raw).optInt("code", -1) == 0 }.getOrDefault(false)
    }

    fun receiveFields(type: Int): Map<String, String> = mapOf(PARAM_TYPE to type.toString())

    /** 固定种子取 cid（`seed < 0` 时退回第一个），便于单测确定化。 */
    fun pickShareCid(seed: Int): String {
        if (SHARE_CIDS.isEmpty()) return ""
        val idx = if (seed < 0) 0 else seed % SHARE_CIDS.size
        return SHARE_CIDS[idx]
    }

    /** 分享经验的**未签名**参数（签名由 `AppSigner` 补 appkey/build/device 等并算 sign）。 */
    fun shareFields(accessKey: String, cid: String): Map<String, String> = mapOf(
        PARAM_ACCESS_KEY to accessKey,
        "oid" to SHARE_OID,
        "panel_type" to "1",
        "share_channel" to "QQ",
        "share_id" to "main.ugc-video-detail.0.0.pv",
        "share_origin" to "vinfo_player",
        "sid" to cid,
        "success" to "true",
    )

    /** 分享接口除了 `code == 0` 还要求返回了 `data.toast`（上游逐字）。 */
    fun shareSucceeded(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return runCatching {
            val jo = JSONObject(raw)
            jo.optInt("code", -1) == 0 && jo.optJSONObject("data")?.optString("toast").orEmpty().isNotEmpty()
        }.getOrDefault(false)
    }

    fun summary(coupons: Int, experience: Boolean, share: Boolean): String {
        val parts = ArrayList<String>(3)
        if (coupons > 0) parts.add("${coupons}张卡券")
        if (experience) parts.add("大会员每日经验")
        if (share) parts.add("每日视频分享经验")
        return parts.joinToString("、")
    }

    fun describe(enabled: Boolean): String = when {
        !enabled -> "off"
        accessKey().isEmpty() -> "waiting access_key"
        else -> "auto receive on host start"
    }

    fun versionNote(): String =
        "上游 CouponAutoReceiver 用宿主 Cookie + appkey 签名；本模块改用 access_key 参数" +
            "（拿不到 Cookie 存储），分享经验那条签名走 LibBili#signQuery；未抓过 access_key 时跳过。"

    /** 券列表按上游数据形状取：`{"code":0,"data":{"list":[…]}}`（兼容裸 `list`）。 */
    private fun list(info: String?): org.json.JSONArray? {
        val raw = info?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val jo = JSONObject(raw)
            jo.optJSONObject("data")?.optJSONArray("list") ?: jo.optJSONArray("list")
        }.getOrNull()
    }

    val KEYS: List<String> = listOf(KEY)
}
