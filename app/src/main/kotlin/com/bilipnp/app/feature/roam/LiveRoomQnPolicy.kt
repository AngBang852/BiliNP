package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「默认原画」（直播）的判据与纯函数层（批次21）。
 *
 *  `patches/okhttp/hooks/RoomPlayInfo.kt`：
 * 请求侧（`hookBefore`）：URL 以 `https://api.live.bilibili.com/xlive/app-room/v2/index/getRoomPlayInfo`
 *   开头且 `qn` 为空或 `"0"` 时，把整个 query 重新签名并塞 `qn=10000`；
 * 响应侧（`hook`）：`code == 0` 时按 `preferBestCodec` 只留「最优」那一条 codec，排序规则
 *   **accept_qn 条数降序 → |requestQn - current_qn| 升序 → hevc 排最后**。
 *
 * 差异（如实写明）：
 * 1. 用 `Utils.signQuery`（patcher 填的宿主签名）；本模块走 [AppSigner] 反射宿主
 *    `LibBili#signQuery`，等价但多一层反射，失败就整项 MISSED，不递未签名 URL；
 * 2. 只在 `qn` 缺失/为 0 时改写，本模块同样如此 —— 用户手选过的清晰度不动；
 * 3. 响应侧对每条 `format.codec` 都收敛到 1 条，本模块沿用；但**不改** `stream` 里的
 *    `protocol_name` 分组（也没改）。
 *
 * 本文件只放纯函数，JSON 手术在 [LiveRoomQnFeature] 里（要 `org.json`，运行期才有）。
 */
internal object LiveRoomQnPolicy {

    /** roam 命名空间下本项占用的站点号（107-110 已被批次19/20 用掉）。 */
    internal const val SITE = 111

    internal const val SIG = "roam.live_max_qn(okhttp getRoomPlayInfo resign + best codec)"

    /** 直播取流接口路径（只比路径，不比整条 URL —— query 里的同名字符串不误伤）。 */
    internal const val API_PATH = "/xlive/app-room/v2/index/getRoomPlayInfo"

    internal const val KEY = Prefs.K_ROAM_LIVE_MAX_QN

    internal const val PARAM_QN = "qn"

    /** 直播「原画」的 qn。 */
    internal const val TARGET_QN = "10000"

    /** 重新签名前必须剔掉的两个参数（宿主签名入口自己补）。 */
    internal const val PARAM_TS = "ts"
    internal const val PARAM_SIGN = "sign"

    internal const val CODEC_HEVC = "hevc"

    internal val KEYS: List<String> = listOf(KEY)

    /** URL 的路径部分（去掉 query）。 */
    internal fun pathOf(url: String): String = url.substringBefore('?')

    /** 去掉 fragment 之后的 query（没有 query 就是空串）。 */
    internal fun queryOf(url: String): String = url.substringAfter('?', "").substringBefore('#')

    internal fun isRoomPlayInfo(url: String?): Boolean = url != null && pathOf(url).contains(API_PATH)

    /** 取单个 query 参数（不 URL 解码 —— 重新签名时按原样回填）。 */
    internal fun paramOrNull(rawQuery: String, name: String): String? {
        if (rawQuery.isEmpty()) return null
        for (piece in rawQuery.split('&')) {
            if (piece.isEmpty()) continue
            val eq = piece.indexOf('=')
            val key = if (eq < 0) piece else piece.substring(0, eq)
            if (key != name) continue
            return if (eq < 0) "" else piece.substring(eq + 1)
        }
        return null
    }

    /** `qn` 缺失或为 `"0"` 才需要抬到原画；其余（用户手选、宿主已指定）一律不动。 */
    internal fun needsRaise(qn: String?): Boolean = qn.isNullOrEmpty() || qn == "0"

    /**
     * 重新签名用的参数表：原 query 逐个回填（**剔掉 ts/sign**），再塞 [extra]。
     *
     * 不看 `appkey` —— 宿主签名入口会带自己的 appkey，多塞一个反而与 sign 不匹配。
     */
    internal fun resignParams(
        rawQuery: String,
        extra: Map<String, String> = mapOf(PARAM_QN to TARGET_QN),
    ): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (rawQuery.isNotEmpty()) {
            for (piece in rawQuery.split('&')) {
                if (piece.isEmpty()) continue
                val eq = piece.indexOf('=')
                val key = if (eq < 0) piece else piece.substring(0, eq)
                val value = if (eq < 0) "" else piece.substring(eq + 1)
                if (key == PARAM_TS || key == PARAM_SIGN) continue
                out[key] = value
            }
        }
        out.putAll(extra)
        return out
    }

    /** 把已签名 query 拼回原 URL；[signedQuery] 为空表示签名失败，返回 null。 */
    internal fun signedUrl(url: String, signedQuery: String): String? =
        if (signedQuery.isBlank()) null else pathOf(url) + "?" + signedQuery

    /**
     * 「最优 codec」的下标（ `preferBestCodec` 的比较器逐条沿用）：
     * `accept_qn` 条数多者优先 → 与请求 qn 差值小者优先 → 非 hevc 优先。
     *
     * 三张表等长；[acceptCounts]/[deltas] 已是调用方算好的中间量（纯函数便于单测）。
     * 空表返回 -1（调用方据此不动 JSON）。
     */
    internal fun bestCodecIndex(
        acceptCounts: List<Int>,
        deltas: List<Int>,
        codecNames: List<String>,
    ): Int {
        val n = minOf(acceptCounts.size, deltas.size, codecNames.size)
        if (n <= 0) return -1
        return (0 until n).sortedWith(
            compareByDescending<Int> { acceptCounts[it] }
                .thenBy { deltas[it] }
                .thenBy { if (codecNames[it] == CODEC_HEVC) 1 else 0 },
        ).first()
    }

    internal fun describe(enabled: Boolean): String = if (!enabled) "off" else "qn=$TARGET_QN + best codec"

    /** 单测守护：把本项的 7.4.0 事实钉在这里，防止后人沿用踩空。 */
    internal fun versionNote(): String =
        "7.4.0: 直播取流走 $API_PATH；本模块反射宿主 LibBili#signQuery(Map) 重新签名；只在 qn 缺失或为 0 时抬到 $TARGET_QN，" +
            "本模块反射宿主 LibBili#signQuery(Map) 重新签名；只在 qn 缺失或为 0 时抬到 $TARGET_QN，" +
            "响应侧按 accept_qn 条数 / qn 差值 / hevc 末位收敛到 1 条 codec（半装：未做 CDN 优选）。"
}
