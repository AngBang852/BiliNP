package com.bilipnp.app.core.update

import org.json.JSONObject

/**
 * 更新清单的**纯逻辑**：解析、校验、比较（2026-12-17）。
 *
 * ## 为什么单开一层纯逻辑
 *
 * 「检查更新」出错的方式几乎全是**数据问题**，不是网络问题：清单里 versionCode 写成字符串、
 * download 被换成 `http://`、changes 是一段 2 万字的更新日志、channel 混进 beta 条目。
 * 这些都能在没有设备、没有网络的情况下用 JVM 单测钉住 —— 所以这里不碰 Android 类型，
 * 也不发请求；`UpdateCenter` 只负责「取字节 + 存结论 + 通知界面」。
 *
 * ## 清单口径（与 `update/update.json` 一一对应）
 *
 * ```json
 * {
 *   "schema": 1,
 *   "channel": "stable",
 *   "versionName": "1.5",
 *   "versionCode": 12,
 *   "publishedAt": "2026-12-20",
 *   "notes": "一句话概括（可选）",
 *   "changes": ["修复…", "新增…"],
 *   "download": { "url": "https://…", "sha256": "…" },
 *   "home": "https://t.me/BiliNP_APP"
 * }
 * ```
 *
 * 清单旁边的 `update.json.sig` 是对原始 UTF-8 字节的 ECDSA/SHA-256 detached 签名，
 * 网络入口必须走 [parseVerified]；裸 [parse] 仅做字段校验，不证明来源。
 *
 * ## 校验口径（宁可「不提示」，也不提示错的）
 *
 * - `schema` 必须**恰好**等于 [SCHEMA]：将来的格式变化由新版 App 自己认识，
 *   老版本读到新 schema 就当没有更新 —— 猜错字段语义比不提示危险得多。
 * - `versionCode` 必须是 1..Int.MAX 的正整数：它是**唯一**的比较依据。
 *   `versionName` 只用于显示（`"1.10" < "1.9"` 这种字符串比较的坑不在这里发生）。
 * - `channel`：本地 stable 只接受 stable；本地 beta 接受 stable/beta（beta 用户不该被打回旧版本）。
 * - `download.url` / `home` 必须 https 且落在**白名单域名**内。清单本身可能被镜像缓存污染，
 *   白名单保证最坏情况下也只是「提示了不存在的版本」，而不是把用户送去任意 APK。
 * - `changes` 逐条 trim、去空、单条截 [MAX_CHANGE_CHARS]、最多 [MAX_CHANGES] 条：
 *   清单由人手写，一条漏了换行就会让整页文本被一个长句撑爆。
 */
internal object UpdateFeed {

    const val SCHEMA = 1
    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_BETA = "beta"

    const val MAX_CHANGES = 40
    const val MAX_CHANGE_CHARS = 200
    const val MAX_NOTES_CHARS = 600
    const val MAX_NAME_CHARS = 32
    const val MAX_DATE_CHARS = 20
    const val MAX_URL_CHARS = 512

    /** 下载条目。`sha256` 为空串 = 清单没给校验值（不是错误，只是没法核对）。 */
    data class Download(val url: String, val sha256: String)

    /** 一份通过校验的更新条目。 */
    data class Update(
        val versionName: String,
        val versionCode: Int,
        val channel: String,
        val publishedAt: String,
        val notes: String,
        val changes: List<String>,
        val download: Download?,
        val home: String,
    )

    /**
     * 允许出现的下载/主页域名。
     *
     * 精确名单 + `*.jsdelivr.net` 后缀（jsDelivr 有 cdn/fastly/gcore 等多个等价域名，
     * 也可能新增，后缀匹配比逐个枚举更抗变；`evil-jsdelivr.net` 这类钓鱼域**不会**命中，
     * 因为后缀要求是 `.jsdelivr.net`，带点）。
     */
    private val EXACT_HOSTS = setOf(
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "gitlab.com",
        "codeberg.org",
        "t.me",
        "telegram.me",
        "telegram.dog",
    )
    private val WILDCARD_SUFFIXES = listOf(".jsdelivr.net")

    private val SHA256 = Regex("^[0-9a-f]{64}$")

    /**
     * 网络入口：先验 detached ECDSA 签名，再做格式校验。
     *
     * SHA-256 只能防传输损坏；若仓库/CDN 被改，攻击者可同时替换清单与哈希。
     * 签名公钥固定在 [UpdateSigning.PUBLIC_KEY_BASE64]，私钥离线保存。
     */
    fun parseVerified(raw: String?, signatureBase64: String?, localChannel: String = CHANNEL_STABLE): Update? {
        if (raw.isNullOrBlank() || !UpdateSigning.verifyPinned(raw, signatureBase64)) return null
        return parse(raw, localChannel)
    }

    /**
     * 仅做格式解析，**不验证来源**。网络调用方必须走 [parseVerified]；
     * 此方法保留给已有纯 JVM 字段校验用例和签名验证后的二次解析。
     *
     * @param localChannel 本机渠道（见 `UpdateSources.CHANNEL`）
     * @return null = 不是有效清单（格式/版本/渠道/数值任一不合），调用方按「本源无结论」处理
     */
    fun parse(raw: String?, localChannel: String = CHANNEL_STABLE): Update? {
        if (raw.isNullOrBlank() || raw.length > 256 * 1024) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        // schema 必须精确相等：未知 schema = 不认识，不是「尽量读一点」。
        // 用 `as? Int` 而不是 optInt：后者会把字符串 "1" 也当成 1。
        if ((root.opt("schema") as? Int) != SCHEMA) return null

        // versionCode 必须是**真正的 JSON 整数**：optInt 会把 "1.5" 截成 1 ——
        // 那种清单是手滑写错了引号，不是「版本 1」。
        val rawCode = root.opt("versionCode")
        val codeLong = when (rawCode) {
            is Int -> rawCode.toLong()
            is Long -> rawCode
            else -> return null
        }
        if (codeLong <= 0 || codeLong > Int.MAX_VALUE) return null
        val code = codeLong.toInt()

        val name = root.optString("versionName").trim()
        if (name.isEmpty()) return null

        val remoteChannel = root.optString("channel", CHANNEL_STABLE).trim().lowercase()
            .takeIf { it == CHANNEL_STABLE || it == CHANNEL_BETA } ?: CHANNEL_STABLE
        if (!channelAccepts(localChannel, remoteChannel)) return null

        val changes = mutableListOf<String>()
        root.optJSONArray("changes")?.let { arr ->
            for (i in 0 until minOf(arr.length(), MAX_CHANGES)) {
                val line = arr.optString(i).trim()
                if (line.isEmpty()) continue
                changes += line.take(MAX_CHANGE_CHARS)
            }
        }

        return Update(
            versionName = name.take(MAX_NAME_CHARS),
            versionCode = code,
            channel = remoteChannel,
            publishedAt = root.optString("publishedAt").trim().take(MAX_DATE_CHARS),
            notes = root.optString("notes").trim().take(MAX_NOTES_CHARS),
            changes = changes,
            download = parseDownload(root.optJSONObject("download")),
            home = root.optString("home").trim().takeIf { isAllowedLink(it) }.orEmpty(),
        )
    }

    /** 远端渠道能否喂给本地：stable 只吃 stable；beta 吃 stable + beta。 */
    fun channelAccepts(local: String, remote: String): Boolean =
        if (local == CHANNEL_BETA) remote == CHANNEL_BETA || remote == CHANNEL_STABLE else remote == CHANNEL_STABLE

    /** 更新判定：**只比 versionCode**。 */
    fun isNewer(remoteCode: Int, localCode: Int): Boolean = remoteCode > localCode

    /**
     * 忽略后是否仍要提示。
     *
     * 用户点过「忽略此版本」只是不想再看到**这一个**版本；再来个更高版本仍要提示，
     * 否则一次忽略会让这个用户永久掉队。
     */
    fun shouldNotice(remoteCode: Int, ignoredCode: Int): Boolean = remoteCode > ignoredCode

    /** 链接白名单（https + 已知域名）。下载/主页跳转前的唯一闸门。 */
    fun isAllowedLink(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_URL_CHARS) return false
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        if (host in EXACT_HOSTS) return true
        return WILDCARD_SUFFIXES.any { host.endsWith(it) && host.length > it.length }
    }

    private fun parseDownload(obj: JSONObject?): Download? {
        if (obj == null) return null
        val url = obj.optString("url").trim()
        if (!isAllowedLink(url)) return null
        val sha = obj.optString("sha256").trim().lowercase()
        return Download(url, if (SHA256.matches(sha)) sha else "")
    }
}