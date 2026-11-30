package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import java.net.URLDecoder

/**
 * 「报告评论审查结果」的纯判定层（批次20）。
 *
 * 判定依据改为**游客视角**（[GuestCommentChecker]）：
 * - 游客能通过 `/x/v2/reply/detail` 精确查到该 rpid ⇒ 评论通过（所有人可见）；
 * - 连续三次游客明确查不到（code 0 无 root / -404 / 12006）⇒ 评论被屏蔽；
 * - 网络错误、风控 -352/-403 等只算 RETRY，不计入任何一侧的证据，继续复查。
 *
 * 为什么不再用宿主的 `ReplyMoss.replyInfo`：9.21 上它对新评论长期返回默认实例，
 * 无法区分「索引延迟」与「被折叠」，旧实现据此秒报「可能被折叠」属于误报。
 *
 * 7.4.0/9.21 锚点（`_scratch/dxq.py` + 真机日志）：
 * - `KReplyMoss#addReply(KAddReplyReq, Continuation)` 存在；`KAddReplyResp` 构造器可观察回包；
 * - `ReplyInfoReply.getDefaultInstance()` 在 9.21 对新评论不可靠（默认实例 ≠ 被屏蔽）；
 * - 发布路径 `POST /x/v2/reply/add`（classes5/classes15 命中，旧宿主兜底）。
 */
internal object CommentCheckPolicy {

    /** 站点号（roam 命名空间，接在批次19 的 107/108/109 之后）。 */
    const val SITE = 110

    /** HookRegistry 用的签名串。 */
    const val SIG = "roam.comment_check(reply/add + anonymous guest detail)"

    /** 发布评论的 okhttp 路径（旧宿主兜底）。 */
    const val PATH_ADD = "/x/v2/reply/add"

    const val MOSS_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyMoss"
    const val REQ_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReq"
    const val REPLY_CLASS = "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReply"
    const val DETAIL_REQ_CLASS = "com.bapis.bilibili.main.community.reply.v1.DetailListReq"
    const val BUSINESS_EXCEPTION = "com.bilibili.lib.moss.api.BusinessException"

    const val MOSS_REPLY_INFO = "replyInfo"
    const val MOSS_DETAIL_LIST = "detailList"
    const val REPLY_INFO_DEFAULT = "getDefaultInstance"

    /** 评论不存在（接口 code=-404）。 */
    const val CODE_NOT_FOUND = -404

    /** 评论已被删除（业务码 12006）。 */
    const val CODE_DELETED = 12006

    /** 第一次检查的延迟（只确认入库，不展示结论）。 */
    const val QUICK_DELAY_MS = 500L

    /** 首次复查延迟：普通 8s、带图 15s（给服务端索引留时间）。 */
    const val NORMAL_DELAY_MS = 8_000L
    const val NORMAL_DELAY_PICTURE_MS = 15_000L

    /** 配置键。 */
    const val KEY = Prefs.K_ROAM_COMMENT_CHECK

    /** 本项只用一个键（供结构性测试遍历）。 */
    val KEYS: List<String> = listOf(KEY)

    /** 最终结论只有两种；RETRY 不产生结论。 */
    enum class Verdict { VALID, BLOCKED }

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

    /** 是否带图（带图评论的首次复查延迟拉长到 15s）。 */
    fun hasPicture(body: String?): Boolean {
        val pictures = formField(body, "pictures") ?: return false
        return pictures.isNotBlank() && pictures != "[]"
    }

    /** 复查间隔：第 0 次（500ms 之后）8s/15s，其后每 10s。 */
    fun recheckDelayMs(attempt: Int, picture: Boolean): Long =
        if (attempt == 0) {
            if (picture) NORMAL_DELAY_PICTURE_MS else NORMAL_DELAY_MS
        } else {
            10_000L
        }

    /** 第 0 次快查的「不可见」不计入屏蔽证据（新评论索引延迟）。 */
    fun nextMisses(attempt: Int, misses: Int): Int = if (attempt == 0) 0 else misses + 1

    /** 连续三次明确游客不可见才判屏蔽。 */
    fun shouldBlock(misses: Int): Boolean = misses >= 3

    /** 结果文案：只有「通过」与「被屏蔽」两种确定结论。 */
    fun message(verdict: Verdict): String = when (verdict) {
        Verdict.VALID -> "评论通过：游客可见"
        Verdict.BLOCKED -> "评论被屏蔽：仅自己可见"
    }

    fun describe(enabled: Boolean): String =
        if (!enabled) "off" else "guard after POST $PATH_ADD -> anonymous guest detail " +
            "(quick ${QUICK_DELAY_MS}ms + recheck ${NORMAL_DELAY_MS}ms/图片 ${NORMAL_DELAY_PICTURE_MS}ms, 3 misses => blocked)"

    /** 判定链路说明（单测逐字守护）。 */
    fun versionNote(): String =
        "游客视角判定：匿名 buvid3/buvid4 → GET /x/v2/reply/detail?type&oid&root=rpid&next=0，" +
            "code==0 且 data.root.rpid==目标 rpid ⇒ 通过；连续三次明确查不到 ⇒ 屏蔽；" +
            "网络/风控只算 RETRY 不计证据。不再使用 ReplyMoss.replyInfo（9.21 对新评论长期默认实例，" +
            "会把索引延迟误判成折叠）。"

    private val CODE_RE = Regex("\"code\"\\s*:\\s*(-?\\d+)")
    private val RPID_RE = Regex("\"rpid\"\\s*:\\s*(\\d+)")
}
