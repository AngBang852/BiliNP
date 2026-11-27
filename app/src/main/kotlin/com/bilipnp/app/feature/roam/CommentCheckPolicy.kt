package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import java.net.URLDecoder

/**
 * 「报告评论审查结果」的纯判定层（批次20）。
 *
 * 上游落点：`utils/CommentChecker.kt`（123 行，被 `patches/okhttp/hooks/ReplyAdd.kt` 调用）：
 * ```kotlin
 * fun checkComment(oid: Long, id: Long, message: String, hasPicture: Boolean) {
 *     if (Settings.CheckComment()) Utils.async(500) {
 *         if (checkCommentInternal(oid, id, message, quick = true) == CheckResult.Valid) {
 *             val delay = if (hasPicture) 15_000L else 8_000L
 *             Utils.async(delay) { checkCommentInternal(oid, id, message, quick = false) }
 *         }
 *     }
 * }
 * // internal：replyInfo(rpid) 抛 BusinessException(code=-404) ⇒ notFound
 * //           !notFound && reply == ReplyInfoReply.getDefaultInstance() ⇒ 再用 detailList 区分
 * //           detailList 抛 BusinessException(code=12006) ⇒ Deleted，否则 Blocked
 * ```
 *
 * 7.4.0 锚点实测（`_scratch/dxq.py`，classes13.dex，2026-10-17）：
 * - `ReplyMoss#<init>()V` 存在（0x10001）+ `replyInfo(ReplyInfoReq)ReplyInfoReply`（0x11）+ `detailList(DetailListReq)DetailListReply`（0x11）；
 * - `ReplyInfoReq$Builder#setRpid(J)`、`ReplyInfoReply#getDefaultInstance()`（static）；
 * - `DetailListReq$Builder#setOid(J)/setRoot(J)/setType(J)` —— 注意 `setType` 收 **J**（上游 `type = 1` 会被 Kotlin 推成 Int，
 *   只因上游同包内联才编译得过；本模块反射必须传 Long，否则 findMethod 按参数类型匹配会落空）；
 * - `com/bilibili/lib/moss/api/BusinessException#getCode()I`（classes3.dex）可用来判 -404 / 12006；
 * - 发布请求是 okhttp `POST /x/v2/reply/add`（classes5.dex、classes15.dex 各 1 条字符串命中）。
 *
 * 与上游的刻意差异（如实「半装」）：
 * 1. 不搬上游的模块关键词自律提醒（`StringDecoder.decode("2yuDZbZG3")` 那三条是作者维护者自用的提示，与功能无关）；
 * 2. 结果用 Toast 而不是 AlertDialog —— 不在别人的 Activity 上弹模态窗打断播放；
 * 3. oid / message 从 `/x/v2/reply/add` 的表单请求体里取；取不到就只能按 rpid 判「有效 / 无效」，
 *    不再细分「被折叠」与「被删除」（`verdict(..., oidKnown = false)`）。
 */
internal object CommentCheckPolicy {

    /** 站点号（roam 命名空间，接在批次19 的 107/108/109 之后）。 */
    const val SITE = 110

    /** HookRegistry 用的签名串。 */
    const val SIG = "roam.comment_check(okhttp reply/add + ReplyMoss.replyInfo)"

    /** 发布评论的 okhttp 路径（宿主 classes5/classes15 命中）。 */
    const val PATH_ADD = "/x/v2/reply/add"

    const val MOSS_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyMoss"
    const val REQ_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReq"
    const val REPLY_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReply"
    const val DETAIL_REQ_CLASS = "com.bapis.bilibili.main.community.reply.v1.DetailListReq"
    const val BUSINESS_EXCEPTION = "com.bilibili.lib.moss.api.BusinessException"

    const val MOSS_REPLY_INFO = "replyInfo"
    const val MOSS_DETAIL_LIST = "detailList"
    const val REPLY_INFO_DEFAULT = "getDefaultInstance"

    /** 评论不存在（上游 `it.code == -404`）。 */
    const val CODE_NOT_FOUND = -404

    /** 评论已被删除（上游 `it.code == 12006`）。 */
    const val CODE_DELETED = 12006

    /** 上游第一次检查的延迟。 */
    const val QUICK_DELAY_MS = 500L

    /** 复查延迟：普通 8s、带图 15s。 */
    const val NORMAL_DELAY_MS = 8_000L
    const val NORMAL_DELAY_PICTURE_MS = 15_000L

    /** 配置键。 */
    const val KEY = Prefs.K_ROAM_COMMENT_CHECK

    /** 本项只用一个键（供结构性测试遍历）。 */
    val KEYS: List<String> = listOf(KEY)

    /** 单次检查的结论。`UNKNOWN` 用于反射链路断掉（拿不到 Moss 实例/请求构造失败）时如实降级。 */
    enum class Verdict { VALID, BLOCKED, DELETED, UNKNOWN }

    /** 路径级判定：`encodedPath` 含 `/x/v2/reply/add` 才算发布请求。 */
    fun isAddReply(path: String?): Boolean = path != null && path.contains(PATH_ADD)

    /** 从响应 JSON 里取 `code`（取不到返 null）。 */
    fun codeOf(json: String?): Int? {
        val raw = json ?: return null
        return CODE_RE.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    /** 从响应 JSON 里取 `data.rpid`（取不到返 null）。 */
    fun rpidOf(json: String?): Long? {
        val raw = json ?: return null
        val value = RPID_RE.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return null
        return if (value > 0L) value else null
    }

    /** 从表单体（`a=1&b=2`）里取一个字段，做 URL 解码。 */
    fun formField(body: String?, name: String): String? {
        val raw = body ?: return null
        for (pair in raw.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            if (pair.substring(0, idx) != name) continue
            return runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrNull()
        }
        return null
    }

    /** 是否带图（上游把带图评论的复查延迟拉长到 15s）。 */
    fun hasPicture(body: String?): Boolean {
        val pictures = formField(body, "pictures") ?: return false
        return pictures.isNotBlank() && pictures != "[]"
    }

    /**
     * 折叠/删除判定（照抄上游的三分支）：
     * `!notFound && replyIsDefault` 才算「异常」，异常里 `deleted` 才是删除，否则折叠；其余为有效。
     *
     * @param oidKnown 如果连 oid 都没取到，`detailList` 无从调用 ⇒ 只能把异常一律记作 [Verdict.BLOCKED]。
     */
    fun verdict(replyIsDefault: Boolean, notFound: Boolean, deleted: Boolean, oidKnown: Boolean = true): Verdict {
        if (notFound) return Verdict.VALID
        if (!replyIsDefault) return Verdict.VALID
        if (!oidKnown) return Verdict.BLOCKED
        return if (deleted) Verdict.DELETED else Verdict.BLOCKED
    }

    /** 复查延迟。 */
    fun normalDelayMs(hasPicture: Boolean): Long =
        if (hasPicture) NORMAL_DELAY_PICTURE_MS else NORMAL_DELAY_MS

    /** Toast 文案（不含上游的资源字符串，本模块自带中文）。 */
    fun message(verdict: Verdict, checked: Boolean): String = when (verdict) {
        Verdict.VALID -> if (checked) "评论已正常公开" else "评论已发出（稍后复查）"
        Verdict.BLOCKED -> "评论可能被折叠，其他用户看不到"
        Verdict.DELETED -> "评论已被删除"
        Verdict.UNKNOWN -> "评论审查结果未知（宿主接口不可用）"
    }

    fun describe(enabled: Boolean): String =
        if (!enabled) "off" else "check after POST $PATH_ADD (quick ${QUICK_DELAY_MS}ms + recheck ${NORMAL_DELAY_MS}ms/图片 ${NORMAL_DELAY_PICTURE_MS}ms)"

    /** 与上游的差异说明（单测逐字守护）。 */
    fun versionNote(): String =
        "上游 utils/CommentChecker.kt 在评论发出后 replyInfo(rpid) 快查一次，" +
            "拿到 ReplyInfoReply.getDefaultInstance() 且异常码不是 -404 时，再 detailList(oid, root=rpid, type=1)" +
            " 用异常码 12006 区分「已被删除」，8s（带图 15s）后复查一次，结果用 AlertDialog 弹出。" +
            "本模块只搬这条判定链（detailList 的 setType 收 J 而不是 I），" +
            "去掉上游的模块关键词自律提醒，结果改用 Toast（半装：oid 取不到时只判有效/无效，不再细分折叠与删除）。"

    private val CODE_RE = Regex("\"code\"\\s*:\\s*(-?\\d+)")
    private val RPID_RE = Regex("\"rpid\"\\s*:\\s*(\\d+)")
}
