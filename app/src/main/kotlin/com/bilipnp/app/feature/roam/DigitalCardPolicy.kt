package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject

/**
 * **收藏集（典藏卡）解析**（2026-11-11 用户：「典藏卡试一试看能不能挖出来」）。
 *
 * ## 挖到的接口（从 `h5/mall/digital-card` 的 `digital-card-next` 包里扒出来的）
 *
 * ```
 * GET /x/garb/v2/mall/home/recommend/list          → 收藏集活动列表（type=dlc_act）
 *      每项 properties: dlc_act_id / dlc_lottery_id / image_cover / sale_count_desc
 * GET /x/vas/dlc_act/lottery/detail/v2?act_id=&lottery_id=
 *      data.item_list[].card_info_list[].card_type_info
 *        name            卡名（如「干杯！洛天依」）
 *        overview_image  卡面图（1242×1863）
 *        scarcity        稀有度：40 = 大隐藏（典藏）、30 = 小隐藏、其他 = 普通
 *      data.scarcity_desc_list  概率说明
 * ```
 *
 * 这就是「典藏卡」：它在**收藏集体系**（dlc_act），不在装扮（suit）的 `suit_items` 里 ——
 * 所以装扮详情页永远看不到它。
 *
 * 纯解析函数，可单测（`DigitalCardPolicyTest`）。
 */
internal object DigitalCardPolicy {

    /** 一个收藏集活动。 */
    data class Act(val actId: Long, val lotteryId: Long, val name: String, val cover: String, val sold: String)

    /** 一张卡。 */
    data class Card(
        val name: String,
        val image: String,
        val scarcity: Int,
        val actName: String,
        /**
         * 动图可播放地址（2026-12-05）。
         *
         * 接口里 `content.animation.animation_video_urls` 通常为 null，只有
         * `animation_url = upos://bucket/path.mp4`。这里把它转成 CDN 直链；
         * 直链可能 403（官方客户端会签名），播放失败时退回 [firstFrame]。
         */
        val animation: String = "",
        /** 动图首帧（静态图，http）。 */
        val firstFrame: String = "",
        /** `material_type=2` 或有 animation 字段 = 动图卡。 */
        val isVideo: Boolean = false,
    ) {
        /** 稀有度文案。 */
        val rarity: String get() = scarcityLabel(scarcity)
    }

    /** 稀有度 → 文案（阈值取自真机数据：大隐藏 40、小隐藏 30）。 */
    fun scarcityLabel(scarcity: Int): String = when {
        scarcity >= 40 -> "大隐藏（典藏）"
        scarcity in 30..39 -> "小隐藏"
        scarcity in 1..29 -> "普通"
        else -> ""
    }

    /** 活动列表里的单项 → [Act]。 */
    fun actOf(item: JSONObject?): Act? {
        val o = item ?: return null
        val p = o.optJSONObject("properties") ?: return null
        if (!p.optString("type").equals("dlc_act", ignoreCase = true)) return null
        val actId = p.optString("dlc_act_id").toLongOrNull()
            ?: o.optLong("item_id", 0L).takeIf { it > 0 } ?: return null
        val lottery = p.optString("dlc_lottery_id").toLongOrNull() ?: 0L
        val name = o.optString("name").trim().ifBlank { "收藏集 #$actId" }
        val cover = p.optString("image_cover")
        val sold = o.optString("sale_count_desc")
        return Act(actId, lottery, name, cover, sold)
    }

    /**
     * `lottery/detail/v2` 的 `data` → 全部卡。
     *
     * 结构：`item_list[]` 是分档（`item_type`），每档里 `card_info_list[]` 才是具体卡面。
     */
    fun cardsOf(data: JSONObject?, actName: String = ""): List<Card> {
        val d = data ?: return emptyList()
        val items = d.optJSONArray("item_list") ?: return emptyList()
        val out = ArrayList<Card>()
        val seen = HashSet<String>()
        for (i in 0 until items.length()) {
            val tier = items.optJSONObject(i) ?: continue
            val list = tier.optJSONArray("card_info_list") ?: continue
            for (k in 0 until list.length()) {
                val info = list.optJSONObject(k)?.optJSONObject("card_type_info") ?: continue
                val name = info.optString("name").trim()
                val image = info.optString("overview_image")
                if (image.isBlank()) continue
                val key = name + "|" + image
                if (!seen.add(key)) continue
                val scarcity = info.optInt("scarcity", tier.optInt("scarcity", 0))
                // 2026-12-05：动图字段。实测 116 张卡里 37 张 material_type=2，
                // 都有 upos:// 地址和 animation_first_frame；animation_video_urls 全为 null。
                val anim = info.optJSONObject("content")?.optJSONObject("animation")
                val videoUrls = anim?.optJSONArray("animation_video_urls")
                val direct = videoUrls?.optString(0).orEmpty().takeIf { it.startsWith("http") }
                val upos = anim?.optString("animation_url").orEmpty()
                val playable = direct ?: uposToHttp(upos)
                val first = anim?.optString("animation_first_frame").orEmpty()
                val isVideo = info.optInt("material_type", 0) == 2 || playable.isNotBlank()
                out.add(
                    Card(
                        name.ifBlank { "未命名卡面" },
                        image,
                        scarcity,
                        actName,
                        animation = playable,
                        firstFrame = first,
                        isVideo = isVideo,
                    ),
                )
            }
        }
        return out
    }

    /** 活动名（`lottery/detail/v2` 的 `data.name`）。 */
    fun actNameOf(data: JSONObject?): String = data?.optString("name").orEmpty().trim()

    // ---- 动图签名地址（2026-12-05 破解） ----------------------------------------

    /**
     * `lottery_home_detail` 返回的一张**带签名视频地址**的卡。
     *
     * ## 破解链路（全部实测）
     *
     * 卡面接口里动图只有 `upos://bucket/path.mp4` 裸协议，直链一律被拒：
     *
     * ```text
     * upos-sz-mirrorcos.bilivideo.com  → 403
     * upos-hz-mirrorakam.akamaized.net → 403
     * ```
     *
     * 官方播放器用的是**服务端签好**的地址（IJK 日志
     * `ijk_play1 ... source=https://...&upsig=...`），签名参数
     * `e/uipk/nbs/deadline/gen/os/oi/trid/mid/platform/og/upsig`。
     * `e` 在 APK 的 dex 与全部 .so 里搜不到（`hits=0`），`upsig` 也不是任何已知
     * playurl 密钥能算出来的 —— 所以它只可能是接口下发。
     *
     * 从 H5 包 `mall-digital-card/digital-card.*.js` 的接口表里逐个试出来：
     *
     * ```text
     * GET /x/vas/dlc_act/lottery_home_detail?act_id=<a>&lottery_id=<l>
     *   data.item_list[].card_info.video_list          签名 mp4（可直接播，约 2 小时有效）
     *   data.item_list[].card_info.video_list_download 下载用
     *   data.act_rights_infos[]                        各场景权益图（含空间头图）
     * ```
     *
     * **匿名可调**（`mid=0&platform=html5`），不需要登录；`act_id` 必填，缺了 `-400`。
     */
    data class VideoCard(
        val cardTypeId: Long,
        val name: String,
        val image: String,
        /** 签名 mp4 地址（约 2 小时有效）。 */
        val videos: List<String> = emptyList(),
        /** 下载专用地址。 */
        val downloads: List<String> = emptyList(),
        val isMute: Boolean = true,
        val scarcity: Int = 0,
    ) {
        val playable: String get() = videos.firstOrNull().orEmpty()
        val downloadUrl: String get() = downloads.firstOrNull() ?: playable
    }

    /** `lottery_home_detail` 的 `data` → 带签名视频地址的卡（只收真动图）。 */
    fun videoCardsOf(data: JSONObject?): List<VideoCard> {
        val d = data ?: return emptyList()
        val items = d.optJSONArray("item_list") ?: return emptyList()
        val out = ArrayList<VideoCard>()
        for (i in 0 until items.length()) {
            val ci = items.optJSONObject(i)?.optJSONObject("card_info") ?: continue
            val videos = stringsOf(ci.optJSONArray("video_list"))
            if (videos.isEmpty()) continue
            val id = ci.optLong("card_type_id", 0L)
            if (id <= 0L) continue
            out.add(
                VideoCard(
                    cardTypeId = id,
                    name = ci.optString("card_name").ifBlank { "card_$id" },
                    image = ci.optString("card_img"),
                    videos = videos,
                    downloads = stringsOf(ci.optJSONArray("video_list_download")),
                    isMute = ci.optInt("is_mute", 1) != 0,
                    scarcity = ci.optInt("card_scarcity", 0),
                ),
            )
        }
        return out
    }

    private fun stringsOf(arr: JSONArray?): List<String> {
        arr ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.startsWith("http")) out.add(s)
        }
        return out
    }

    /**
     * 签名地址是否已过期（`deadline` 是秒级时间戳，留 5 分钟余量）。
     *
     * 签名地址约 2 小时有效，缓存下来必须检查；过期就重新拉 `lottery_home_detail`。
     */
    fun isExpired(url: String, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (url.isBlank()) return true
        if (!url.contains("deadline=")) return false
        val m = Regex("[?&]deadline=(\\d+)").find(url) ?: return false
        val at = m.groupValues[1].toLongOrNull() ?: return false
        return at - 300L <= nowSec
    }

    /**
     * `upos://bucket/path` → CDN 直链（2026-12-05）。
     *
     * 官方客户端会再带 `deadline/upsig` 签名；这里只能给出裸直链，
     * 播放失败时由调用方退回首帧，不假装能播。
     */
    fun uposToHttp(raw: String): String {
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (!raw.startsWith("upos://")) return ""
        val rest = raw.removePrefix("upos://")
        val path = rest.substringAfter('/', "")
        if (path.isBlank()) return ""
        return "https://upos-sz-mirrorcos.bilivideo.com/$path"
    }
}