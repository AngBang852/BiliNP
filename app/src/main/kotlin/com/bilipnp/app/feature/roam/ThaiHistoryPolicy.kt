package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import java.net.URLDecoder

/**
 * 「本地保存泰区视频播放进度」的纯逻辑（批次27）。
 *
 *  `patches/okhttp/hooks/HistoryReport.kt` 只做一件事：拦宿主上报进度的那条
 * `POST /x/v2/history/report` 表单，`maybeThailand(sid, epId)` 判定是泰区后调
 * `utils/KtUtils.kt:303 saveVideoHistory(sid, epId, progress)` 把进度写进本地
 * `vhPrefs`（`"<sid>" -> "<lastEpId>,<epId>|<progress>,<epId>|<progress>"`）。
 *
 * 7.4.0 的现实差异（如实写进 [versionNote]）：
 * **回填**侧全在 `patches/protobuf/BangumiPlayUrlHook.kt`（`getVideoHistory(seasonId)`
 *   写回 `PlayViewUniteReply`），而 7.4.0 没有 `com.bapis.bilibili.app.viewunite.*` 整族，
 *   所以回填通道不存在 ⇒ 本模块只做**记录**这一半；
 * 泰区判定在模块里没有 `seasonAreasCache`（那是区限解锁钩子攒出来的），
 *   因此不判断区，只在开关打开、且宿主上报成功时记录 —— 记录本身无害，
 *   非泰区进度云端本来就有。
 */
internal object ThaiHistoryPolicy {

    const val SITE = 117
    const val SIG = "roam.thai_history(okhttp /x/v2/history/report -> local prefs)"

    const val KEY = Prefs.K_ROAM_THAI_HISTORY

    const val PATH_REPORT = "/x/v2/history/report"

    /** 记录键前缀，落在 `roam.` 命名空间内 ⇒ 天然进 `Prefs.snapshot()`，配置备份一起带走。 */
    const val KEY_PREFIX = "roam.th.history."

    const val SEP_ITEM = ","
    const val SEP_FIELD = "|"

    /** 一部番最多记这么多集，防止长番把一条偏好撑爆。 */
    const val MAX_ITEMS = 64

    fun isReport(path: String?): Boolean = path.orEmpty().contains(PATH_REPORT)

    /** 宿主上报接口的成功判据：`{"code":0,...}`。 */
    fun isOk(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return Regex("\"code\"\\s*:\\s*(\\d+)").find(raw)?.groupValues?.get(1) == "0"
    }

    fun localKey(sid: Long): String = "$KEY_PREFIX$sid"

    /** `application/x-www-form-urlencoded` 取一个字段（URL 解码；没有返回 null）。 */
    fun formField(body: String?, name: String): String? {
        val raw = body?.trim().orEmpty()
        if (raw.isEmpty()) return null
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val at = pair.indexOf('=')
            val k = if (at < 0) pair else pair.substring(0, at)
            if (k != name) continue
            val v = if (at < 0) "" else pair.substring(at + 1)
            return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
        }
        return null
    }

    fun longField(body: String?, name: String): Long? = formField(body, name)?.trim()?.toLongOrNull()

    /** 进度没有意义时（0 / 负）不记 —— 也是先上报再存，这里只是少写脏数据。 */
    fun shouldSave(progress: Long): Boolean = progress > 0

    /** 把 `"<epId>|<progress>,<epId>|<progress>"` 解析成有序表（同集去重，保留最后写入的）。 */
    fun parseRecord(raw: String?): Map<Long, Long> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Long, Long>()
        for (item in text.split(SEP_ITEM)) {
            val piece = item.trim()
            if (piece.isEmpty()) continue
            val parts = piece.split(SEP_FIELD)
            if (parts.size != 2) continue
            val ep = parts[0].trim().toLongOrNull() ?: continue
            val progress = parts[1].trim().toLongOrNull() ?: continue
            out[ep] = progress
        }
        return out
    }

    /** 合并一条记录，输出可直接写进偏好的字符串（按 epId 升序、上限 [MAX_ITEMS] 集）。 */
    fun mergeRecord(raw: String?, epId: Long, progress: Long): String {
        val merged = LinkedHashMap(parseRecord(raw))
        merged[epId] = progress
        return merged.entries
            .sortedBy { it.key }
            .take(MAX_ITEMS)
            .joinToString(SEP_ITEM) { "${it.key}$SEP_FIELD${it.value}" }
    }

    /** 某一集的进度（没有记录返回 null）。 */
    fun progressOf(raw: String?, epId: Long): Long? = parseRecord(raw)[epId]

    /** 记录条数（菜单小字与状态行都用它，避免假装有更"聪明"的实现）。 */
    fun count(raw: String?): Int = parseRecord(raw).size

    fun describe(enabled: Boolean): String = when {
        !enabled -> "off"
        else -> "record only (no restore on 7.4.0)"
    }

    fun versionNote(): String =
            "7.4.0 无 viewunite 整族 ⇒ 本模块只记录不回填，" +
            "记录键在 roam.th.history.<sid> 下，会随配置备份导出。"

    val KEYS: List<String> = listOf(KEY)
}
