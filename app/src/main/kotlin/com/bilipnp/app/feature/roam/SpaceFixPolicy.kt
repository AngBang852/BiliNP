package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * 「修复UP主空间」的判据与重建层（批次22）。
 *
 * 上游 `patches/okhttp/hooks/Space.kt:41-47` + `api/BiliRoamingApi.kt:567-591 getSpace(mid)`：
 * 当 `/x/v2/space` 返回 `code != 0`（常见是被风控/隐私设置挡住）时，改用**账号卡的公开接口**
 * `https://account.bilibili.com/api/member/getCardByMid?mid=$mid` 取到 `card`，
 * 再用它拼一份「最小可用」的空间 JSON 顶上（`{"code":0,"data":{…}}`）。
 *
 * 与上游的差异（如实写明）：
 * 1. 上游把重建 JSON 写成一大段字符串模板；本模块用 `org.json` 逐字段构造，字段集与上游一致；
 * 2. `description` / `sign` 里的来源标记从「该页面由哔哩漫游修复」改成「该页面由哔哩NP修复」；
 * 3. 卡片接口取不到（非 0 / 缺 `card` / 缺 `level_info`）时**原样放行**宿主响应，不覆盖成空空间 ——
 *    这点与上游一致（上游同样 `?: return response`）。
 *
 * 该接口**不需要签名**（公开账号卡），所以本项不依赖 [AppSigner]。
 */
internal object SpaceFixPolicy {

    /** roam 命名空间下本项占用的站点号。 */
    internal const val SITE = 112

    internal const val SIG = "roam.fix_space(okhttp /x/v2/space + getCardByMid rebuild)"

    internal const val KEY = Prefs.K_ROAM_FIX_SPACE

    /** 空间接口路径（只比路径，不比整条 URL）。 */
    internal const val PATH_SPACE = "/x/v2/space"

    /** 上游 `BiliRoamingApi.kt:31` 的常量，逐字照抄。 */
    internal const val CARD_URL = "https://account.bilibili.com/api/member/getCardByMid"

    internal const val MARK = "该页面由哔哩NP修复"

    internal val KEYS: List<String> = listOf(KEY)

    internal fun isSpace(path: String?): Boolean = path != null && path.contains(PATH_SPACE)

    /** 从 query 里取 `vmid`（上游用 `Uri.getQueryParameter("vmid")`，这里手写以便单测）。 */
    internal fun vmidOf(rawQuery: String): Long? {
        val raw = LiveRoomQnPolicy.paramOrNull(rawQuery, "vmid") ?: return null
        return raw.toLongOrNull()?.takeIf { it > 0 }
    }

    internal fun cardUrl(mid: Long): String = "$CARD_URL?mid=$mid"

    /** 宿主响应是否「坏到需要修」——判据与上游一致：`code != 0`（含解析失败）。 */
    internal fun shouldFix(responseText: String?): Boolean {
        val raw = responseText ?: return true
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return true
        return root.optInt("code") != 0
    }

    /**
     * 用账号卡 JSON 重建空间 JSON（整体 `{"code":0,"data":{…}}`）。
     *
     * 字段集逐条对齐上游 `getSpace`；缺 `card` / `level_info` / `official_verify` 任一项就返回 null。
     */
    internal fun rebuild(cardText: String?, mid: Long): String? {
        val raw = cardText ?: return null
        val content = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (content.optInt("code") != 0) return null
        val card = content.optJSONObject("card") ?: return null
        val levelInfo = card.optJSONObject("level_info") ?: return null
        val officialVerify = card.optJSONObject("official_verify") ?: return null

        val data = JSONObject()
            .put("relation", -999)
            .put("guest_relation", -999)
            .put("default_tab", "video")
            .put("is_params", true)
            .put("setting", setting())
            .put("tab", tab())
            .put(
                "card",
                JSONObject()
                    .put("mid", mid.toString())
                    .put("name", card.optString("name"))
                    .put("approve", false)
                    .put("sex", card.optString("sex"))
                    .put("rank", card.optString("rank"))
                    .put("face", card.optString("face"))
                    .put("DisplayRank", "")
                    .put("regtime", 0)
                    .put("spacesta", 0)
                    .put("birthday", "")
                    .put("place", "")
                    .put("description", MARK)
                    .put("article", 0)
                    .put("attentions", JSONObject.NULL)
                    .put("fans", card.optInt("fans", 114))
                    .put("friend", card.optInt("friend", 514))
                    .put("attention", card.optInt("attention", 233))
                    .put("sign", "【$MARK】${card.optString("sign")}")
                    .put(
                        "level_info",
                        JSONObject()
                            .put("current_level", levelInfo.optInt("current_level"))
                            .put("current_min", levelInfo.optInt("current_min"))
                            .put("current_exp", levelInfo.optInt("current_exp"))
                            .put("next_exp", levelInfo.optInt("next_exp").toString()),
                    )
                    .put(
                        "pendant",
                        JSONObject()
                            .put("pid", 0).put("name", "").put("image", "")
                            .put("expire", 0).put("image_enhance", "").put("image_enhance_frame", ""),
                    )
                    .put(
                        "nameplate",
                        JSONObject()
                            .put("nid", 0).put("name", "").put("image", "")
                            .put("image_small", "").put("level", "").put("condition", ""),
                    )
                    .put(
                        "official_verify",
                        JSONObject()
                            .put("type", officialVerify.optInt("type"))
                            .put("desc", officialVerify.optString("desc"))
                            .put("role", 3)
                            .put("title", officialVerify.optString("desc")),
                    )
                    .put("vip", vip())
                    .put("silence", 0)
                    .put("end_time", 0)
                    .put("silence_url", "")
                    .put("likes", JSONObject().put("like_num", 0).put("skr_tip", MARK))
                    .put("pr_info", JSONObject())
                    .put("relation", JSONObject().put("status", 1))
                    .put("is_deleted", 0)
                    .put(
                        "honours",
                        JSONObject().put(
                            "colour",
                            JSONObject().put("dark", "#CE8620").put("normal", "#F0900B"),
                        ).put("tags", JSONObject.NULL),
                    )
                    .put("profession", JSONObject()),
            )
            .put(
                "images",
                JSONObject()
                    .put("imgUrl", "https://i0.hdslb.com/bfs/album/16b6731618d911060e26f8fc95684c26bddc897c.jpg")
                    .put("night_imgurl", "https://i0.hdslb.com/bfs/album/ca79ebb2ebeee86c5634234c688b410661ea9623.png")
                    .put("has_garb", true)
                    .put("goods_available", true),
            )
            .put(
                "live",
                JSONObject()
                    .put("roomStatus", 0).put("roundStatus", 0).put("liveStatus", 0)
                    .put("url", "").put("title", "").put("cover", "").put("online", 0)
                    .put("roomid", 0).put("broadcast_type", 0).put("online_hidden", 0).put("link", ""),
            )
            .put(
                "archive",
                JSONObject()
                    .put(
                        "order",
                        JSONArray()
                            .put(JSONObject().put("title", "最新发布").put("value", "pubdate"))
                            .put(JSONObject().put("title", "最多播放").put("value", "click")),
                    )
                    .put("count", 9999)
                    .put("item", JSONArray()),
            )

        // 其余「空列表 + 计数 0」的板块，字段名与上游逐个对齐。
        for (name in EMPTY_SECTIONS) {
            data.put(name, JSONObject().put("count", 0).put("item", JSONArray()))
        }
        data.put("article", JSONObject().put("count", 0).put("item", JSONArray()).put("lists_count", 0).put("lists", JSONArray()))
        data.put("fans_effect", JSONObject())
        data.put(
            "tab2",
            JSONArray()
                .put(JSONObject().put("title", "动态").put("param", "dynamic"))
                .put(
                    JSONObject().put("title", "投稿").put("param", "contribute")
                        .put("items", JSONArray().put(JSONObject().put("title", "视频").put("param", "video"))),
                ),
        )

        return runCatching { JSONObject().put("code", 0).put("data", data).toString() }.getOrNull()
    }

    private val EMPTY_SECTIONS = listOf(
        "series", "play_game", "season", "coin_archive", "like_archive",
        "audios", "favourite2", "comic", "ugc_season", "cheese",
    )

    private fun setting(): JSONObject = JSONObject()
        .put("fav_video", 0).put("coins_video", 0).put("likes_video", 0).put("bangumi", 0)
        .put("played_game", 0).put("groups", 0).put("comic", 0).put("bbq", 0).put("dress_up", 0)
        .put("disable_following", 0).put("live_playback", 1).put("close_space_medal", 0)
        .put("only_show_wearing", 0)

    private fun tab(): JSONObject = JSONObject()
        .put("archive", true).put("article", true).put("clip", true).put("album", true)
        .put("favorite", false).put("bangumi", false).put("coin", false).put("like", false)
        .put("community", false).put("dynamic", true).put("audios", true).put("shop", false)
        .put("mall", false).put("ugc_season", false).put("comic", false).put("cheese", false)
        .put("sub_comic", false).put("activity", false).put("series", false)

    private fun vip(): JSONObject = JSONObject()
        .put("vipType", 0).put("vipDueDate", 0).put("dueRemark", "").put("accessStatus", 0)
        .put("vipStatus", 0).put("vipStatusWarn", "").put("themeType", 0)
        .put(
            "label",
            JSONObject()
                .put("path", "").put("text", "").put("label_theme", "").put("text_color", "")
                .put("bg_style", 0).put("bg_color", "").put("border_color", ""),
        )

    internal fun describe(enabled: Boolean): String = if (enabled) "rebuild from getCardByMid" else "off"

    internal fun versionNote(): String =
        "7.4.0: /x/v2/space 返回 code!=0 时，用公开账号卡 $CARD_URL?mid= 取 card，" +
            "拼最小可用空间 JSON（description/sign 带「$MARK」标记）；卡片接口本身不需要签名。" +
            "半装：archive/season 等板块只给 count=0 的空列表，不搬上游的动态/投稿列表。"
}
