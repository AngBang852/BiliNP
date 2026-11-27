package com.bilipnp.app.feature.roam

/**
 * 批次8 · C 区「UPOS / CDN」四项（2026-10-15 第八段）的**纯逻辑半边**。
 *
 * ## 这四项在上游是什么
 *
 * | 清单行 | 清单名 | 上游等价物 |
 * | --- | --- | --- |
 * | 206 | UPOS 服务器设置 | `Settings.UposHost`（键 `upos_host`，RadioGroupPreference 单选 20 个官方线路） |
 * | 207 | UPOS 服务器测速 | `SpeedTestDialog`（拿一条真实播放地址做 HTTP 测速，挑最快线路） |
 * | 208 | 应用 UPOS 到所有视频 | 上游把替换写进 `PlayUrlPatch`/`UposReplacer`，UGC 与 PGC 都过同一段 |
 * | 209 | 加速 CDN 设置 | `Settings.PreferStableCdn`（键 `prefer_stable_cdn`）→ `PlayUrlPatch.onBuildMediaAssetSegment` |
 *
 * 上游 `UposReplacer.replaceUpos(url)`（`integrations/.../utils/UposReplacer.kt:89-97`）逐字语义：
 * ```
 * if (needReplace) {
 *     val uri = Uri.parse(this)
 *     val newUpos = uri.getQueryParameter("xy_usource") ?: upos
 *     uri.buildUpon().authority(newUpos).build().toString().replaceUposBw()
 * } else replaceUposBw()
 * // replaceUposBw = replace(urlBwRegex /* (bw=[^&]*) */, "bw=1280000")
 * ```
 * 上游 `PlayUrlPatch.onBuildMediaAssetSegment`（`:15-45`）逐字语义：当前 URL 是 pcdn/bcache/oss 时，
 * 按 `mirror > (非 pcdn 非 bcache) > (非 pcdn)` 三级优先挑一条备选提为主线路，原主线路退到备选；
 * 路径含 `live` 时不动。
 *
 * ## 本模块的**刻意偏离**（都写在这里，别去上游找）
 *
 * 1. **不做任何网络代理、不引入自建服务器**。上游「测速」要先调它自己的接口拿一条真实播放地址
 *    （`SpeedTestDialog.getTestUrl()` 走 `BiliRoamingApi.getPlayUrl`），本模块没有也不会有这种服务器，
 *    所以测速改成**纯本地 TCP 建连时延**（见 [UposSpeedTestAction]）——不发一个字节、不碰第三方接口。
 * 2. 上游 `UposReplacer.baseUposList` 会**偷偷发一次 playView** 去枚举官方线路；本模块改成**静态线路表**
 *    [HOSTS]（就是上游 `biliroaming_upos_values` 那 20 个值），不做隐式联网。
 * 3. 上游在 `IjkMediaAsset$MediaAssertSegment` 上改（asset 级、覆盖 UGC+PGC+直播）；本模块改在
 *    **playurl 响应对象**上（`DashVideo.baseUrl`/`backupUrl`、`DashItem` 同理），因为
 *    `MediaAssertSegment` 只有公开字段没有 setter，改它要额外 hook builder，收益不抵风险。
 *    代价：直播线路不在覆盖范围内（上游的 UPOS 设置本来也主要作用于点播）。
 *
 * 纯逻辑：**不 import android.\***，全部可跑 JVM 单测（见 `UposPolicyTest`）。
 */
internal object UposPolicy {

    /** 站点号：roam 名下 50（46=字幕语言、47=隐藏功能门控、48=字幕样式、49=生成简中字幕）。 */
    const val SITE = 50

    const val TITLE = "UPOS / CDN"
    const val SUMMARY = "改播放地址的线路（UPOS 主机替换 / 优先稳定线路）；不代理流量、不改画质"

    // ---- 站点签名（HookRegistry 的唯一性靠 feature+site+sig）----
    const val SIG_UGC = "roam.upos(PlayURLMoss.playView)"
    const val SIG_PGC = "roam.upos.pgc(PlayURLMoss.playView)"
    const val SIG_PGC_COMIC = "roam.upos.pgc(PlayURLMoss.playViewComic)"

    // ---- 锚点（dexsql dataset-2 = apk740 全 18 dex 实证，见 docs 评审）----
    /** UGC playurl：file_id=12（classes13.dex），`playView(PlayViewReq)PlayViewReply` 12 opcodes。 */
    const val UGC_MOSS_CLASS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    const val UGC_REQ_CLASS = "com.bapis.bilibili.app.playurl.v1.PlayViewReq"

    /** PGC（番剧/影视）：`playView` 12 opcodes、`playViewComic` 12 opcodes。 */
    const val PGC_MOSS_CLASS = "com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss"
    const val PGC_REQ_CLASS = "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq"

    const val METHOD_PLAY_VIEW = "playView"
    const val METHOD_PLAY_VIEW_COMIC = "playViewComic"

    // ---- 回复对象的读写面（UGC 与 PGC 是两套同名类，全部按方法名反射）----
    const val METHOD_GET_VIDEO_INFO = "getVideoInfo"
    const val METHOD_GET_STREAM_LIST = "getStreamListList"
    const val METHOD_GET_DASH_VIDEO = "getDashVideo"
    const val METHOD_GET_DASH_AUDIO_LIST = "getDashAudioList"
    const val METHOD_GET_BASE_URL = "getBaseUrl"
    const val METHOD_SET_BASE_URL = "setBaseUrl"
    const val METHOD_GET_BACKUP_URL_LIST = "getBackupUrlList"
    const val METHOD_SET_BACKUP_URL = "setBackupUrl"

    /** 上游把 `bw=` 一律改成这个值（`UposReplacer.replaceUposBw`）。 */
    const val BW_PARAM = "bw"
    const val BW_VALUE = "1280000"

    /** 上游 `radioEntryValues[0]` 的「不替换」哨兵（`arrays.xml` 里就是字面量 `$1`）。 */
    const val NON_UPOS = "\$1"

    const val MAX_HOST_LEN = 253

    /** URL 里自带的线路来源参数（上游优先用它，其次才用设置里的 host）。 */
    const val PARAM_USOURCE = "xy_usource"

    /** 一条官方 UPOS 线路（标签取自上游 `biliroaming_upos_entries`，值取自 `biliroaming_*_host`）。 */
    data class Host(val label: String, val host: String)

    /** 20 条官方线路，顺序与上游 `biliroaming_upos_values` 一致（跳过第 0 位「不替换」）。 */
    val HOSTS: List<Host> = listOf(
        Host("ali（阿里）", "upos-sz-mirrorali.bilivideo.com"),
        Host("alib（阿里）", "upos-sz-mirroralib.bilivideo.com"),
        Host("alio1（阿里）", "upos-sz-mirroralio1.bilivideo.com"),
        Host("bos（百度）", "upos-sz-mirrorbos.bilivideo.com"),
        Host("cos（腾讯）", "upos-sz-mirrorcos.bilivideo.com"),
        Host("cosb（腾讯）", "upos-sz-mirrorcosb.bilivideo.com"),
        Host("coso1（腾讯）", "upos-sz-mirrorcoso1.bilivideo.com"),
        Host("hw（华为）", "upos-sz-mirrorhw.bilivideo.com"),
        Host("hwb（华为）", "upos-sz-mirrorhwb.bilivideo.com"),
        Host("hwo1（华为）", "upos-sz-mirrorhwo1.bilivideo.com"),
        Host("08c（华为）", "upos-sz-mirror08c.bilivideo.com"),
        Host("08h（华为）", "upos-sz-mirror08h.bilivideo.com"),
        Host("08ct（华为）", "upos-sz-mirror08ct.bilivideo.com"),
        Host("tf_hw（华为）", "upos-tf-all-hw.bilivideo.com"),
        Host("tf_tx（腾讯）", "upos-tf-all-tx.bilivideo.com"),
        Host("akamai（Akamai 海外）", "upos-hz-mirrorakam.akamaized.net"),
        Host("aliov（阿里海外）", "upos-sz-mirroraliov.bilivideo.com"),
        Host("cosov（腾讯海外）", "upos-sz-mirrorcosov.bilivideo.com"),
        Host("hwov（华为海外）", "upos-sz-mirrorhwov.bilivideo.com"),
        Host("hk_bcache（Bilibili 海外）", "cn-hk-eq-bcache-01.bilivideo.com"),
    )

    /** 线路类别：稳定镜像 / 对象存储 / bcache / pcdn。 */
    enum class Line { MIRROR, OSS, BCACHE, PCDN }

    // ---------------------------------------------------------------- 线路判定

    /**
     * 线路分类。判定顺序与上游 `isPCdnUpos`/`isBCacheUpos`/`isOssUpos` 一致：
     * pcdn（`szbdyd.com`、`.mcdn.bilivideo`、纯 IP）→ bcache（`cn-*.bilivideo`）→ oss（authority 含 `oss`）→ 其余算镜像。
     */
    fun classify(url: String?): Line {
        val authority = authorityOf(url) ?: return Line.MIRROR
        if (isPcdnAuthority(authority)) return Line.PCDN
        if (isBCacheAuthority(authority)) return Line.BCACHE
        if (authority.contains("oss", ignoreCase = true)) return Line.OSS
        return Line.MIRROR
    }

    /** 稳定线路 = 镜像。上游的「稳定」判据是「不是 pcdn/bcache/oss」。 */
    fun isStable(url: String?): Boolean = classify(url) == Line.MIRROR

    private fun isPcdnAuthority(authority: String): Boolean {
        val host = hostOnly(authority)
        if (host.contains("szbdyd.com", ignoreCase = true)) return true
        if (host.contains(".mcdn.bilivideo", ignoreCase = true)) return true
        return isIpv4(host)
    }

    private fun isBCacheAuthority(authority: String): Boolean {
        val host = hostOnly(authority)
        return host.startsWith("cn-", ignoreCase = true) && host.contains(".bilivideo", ignoreCase = true)
    }

    private fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull()?.let { it in 0..255 } ?: false)
        }
    }

    // ---------------------------------------------------------------- URL 改写

    /**
     * 上游 `UposReplacer.replaceUpos(url, upos)` 的等价实现（纯字符串手术，可 JVM 单测）。
     *
     * - `host` 为空时只做 `bw=` 归一（与上游 `needReplace=false` 分支一致）。
     * - URL 自带 `xy_usource` 时**以它为准**（上游就是这么写的，用来尊重服务端指定的线路）。
     * - 只换 authority（host[:port]），scheme/路径/查询串/fragment 原样保留。
     */
    fun replaceUpos(url: String?, host: String?, rewriteBw: Boolean = true): String? {
        if (url.isNullOrEmpty()) return null
        val parsed = split(url)
        val requested = parseHost(host)
        val fromUrl = parsed.queryValue(PARAM_USOURCE)
        val effective = fromUrl?.let { parseHost(it) }.orEmpty().ifEmpty { requested }
        val withAuthority = if (effective.isEmpty()) {
            url
        } else {
            parsed.copy(authority = effective).join()
        }
        return if (rewriteBw) rewriteBwParam(withAuthority) else withAuthority
    }

    /**
     * 把查询串里的 `bw=<数字>` 改成 [BW_VALUE]；没有这个形态时原样返回。
     *
     * ★ 上游是正则 `bw=\d+` 替换，所以**裸 `bw`（无值）与 `bw=abc` 都不算命中** ——
     * 早期版本按「键名等于 bw」就补 `=1280000`，会把 `?bw` 写成 `?bw=1280000`，
     * 与上游口径不符（单测 `bw rewrite leaves urls without bw alone` 抓到）。
     */
    fun rewriteBwParam(url: String): String {
        val parsed = split(url)
        if (parsed.query == null) return url
        val pairs = parsed.query.split('&')
        var touched = false
        val rewritten = pairs.joinToString("&") { pair ->
            val eq = pair.indexOf('=')
            val key = if (eq < 0) pair else pair.substring(0, eq)
            val value = if (eq < 0) "" else pair.substring(eq + 1)
            if (key == BW_PARAM && value.isNotEmpty() && value.all { it.isDigit() }) {
                touched = true
                "$BW_PARAM=$BW_VALUE"
            } else {
                pair
            }
        }
        if (!touched) return url
        return parsed.copy(query = rewritten).join()
    }

    /** 上游 `PlayUrlPatch` 里 `uri.encodedPath.contains("live")` 的跳过判据。 */
    fun isLivePath(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        return split(url).path.contains("live")
    }

    /**
     * 上游 `PlayUrlPatch.onBuildMediaAssetSegment` 的挑线逻辑：返回 `新主线路 to 新备选列表`，
     * `null` 表示不需要改动（当前已是稳定线路 / 没有可用备选）。
     *
     * 优先级逐字对齐上游三级 `find`：① 非 pcdn 非 bcache 非 oss（镜像）② 非 pcdn 非 bcache ③ 非 pcdn。
     */
    fun pickStable(primary: String?, backups: List<String>?): Pair<String, List<String>>? {
        if (primary.isNullOrEmpty()) return null
        val list = backups.orEmpty().filter { it.isNotEmpty() && it != primary }
        if (list.isEmpty()) return null
        if (isStable(primary)) return null
        val picked = list.firstOrNull { classify(it) == Line.MIRROR }
            ?: list.firstOrNull { classify(it) != Line.PCDN && classify(it) != Line.BCACHE }
            ?: list.firstOrNull { classify(it) != Line.PCDN }
            ?: return null
        val rest = list.filter { it != picked } + primary
        return picked to rest
    }

    // ---------------------------------------------------------------- host 解析

    /**
     * 把用户输入规范成主机名：允许粘贴整条 URL（只取 authority）、允许带端口；
     * 空串、`$1`、含空白/斜杠/非法字符、超长、没有点的一律当「不替换」（返回 `""`）。
     */
    fun parseHost(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == NON_UPOS) return ""
        val afterScheme = trimmed.substringAfter("://", trimmed)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.length > MAX_HOST_LEN) return ""
        if (!authority.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }) return ""
        if (!authority.contains('.')) return ""
        return authority
    }

    /** 用户可读的主机名（空 → 「不替换」）。 */
    fun hostLabel(host: String?): String = parseHost(host).ifEmpty { "不替换" }

    /** 该 host 是否在上游官方线路表里（菜单摘要用）。 */
    fun isKnownHost(host: String?): Boolean {
        val normalized = parseHost(host)
        return normalized.isNotEmpty() && HOSTS.any { it.host == normalized }
    }

    // ---------------------------------------------------------------- 测速结果缓存

    /** 测速缓存编码：`host=ms;host=ms`（与 `SponsorStats` 一样的极简键值串，方便一眼看懂）。 */
    fun encodeSpeedResult(entries: List<Pair<String, Long>>): String =
        entries.filter { it.first.isNotBlank() && it.second >= 0L }
            .take(MAX_SPEED_ENTRIES)
            .joinToString(";") { "${it.first}=${it.second}" }

    /**
     * 测速结果（**时延 + 速度**）的编码：`host=ms|kbps`。
     *
     * ★ 2026-10-31 用户：「你这个是测的延迟应该还加上速度」——
     * 原格式只有 ms，现在多存一个 kbps（0 = 没测到速度/无可用地址）。
     * 老格式 `host=ms` 仍然能读（kbps 视为 0），所以升级不会清掉旧结果。
     */
    fun encodeSpeedFull(entries: List<Triple<String, Long, Long>>): String =
        entries.filter { it.first.isNotBlank() && it.second >= 0L }
            .take(MAX_SPEED_ENTRIES)
            .joinToString(";") { "${it.first}=${it.second}|${it.third.coerceAtLeast(0L)}" }

    fun decodeSpeedFull(raw: String?): List<Triple<String, Long, Long>> =
        raw?.split(';').orEmpty().mapNotNull { chunk ->
            val host = chunk.substringBefore('=', "").trim()
            val rest = chunk.substringAfter('=', "")
            val ms = rest.substringBefore('|').trim().toLongOrNull()
            val kbps = rest.substringAfter('|', "").trim().toLongOrNull() ?: 0L
            if (host.isEmpty() || ms == null || ms < 0L) null else Triple(host, ms, kbps)
        }

    fun decodeSpeedResult(raw: String?): List<Pair<String, Long>> =
        raw?.split(';').orEmpty().mapNotNull { chunk ->
            val host = chunk.substringBefore('=', "").trim()
            val ms = chunk.substringAfter('=', "").substringBefore('|').trim().toLongOrNull()
            if (host.isEmpty() || ms == null || ms < 0L) null else host to ms
        }

    /** 最快的线路（缓存里 ms 最小的一条）；空缓存 → null。 */
    fun fastest(raw: String?): Pair<String, Long>? =
        decodeSpeedResult(raw).minByOrNull { it.second }

    fun speedSummary(raw: String?): String {
        val entries = decodeSpeedResult(raw)
        if (entries.isEmpty()) return "未测速"
        val head = entries.take(3).joinToString(" · ") { "${it.first} ${it.second}ms" }
        return if (entries.size > 3) "$head · 共 ${entries.size} 条" else head
    }

    // ---------------------------------------------------------------- 菜单摘要

    fun describe(host: String?, applyAll: Boolean, stableCdn: Boolean, speedRaw: String?): String {
        val parts = mutableListOf<String>()
        val normalized = parseHost(host)
        parts += when {
            normalized.isEmpty() -> "线路替换：关"
            isKnownHost(normalized) -> "线路替换：$normalized（官方线路）"
            else -> "线路替换：$normalized（自定义，未在官方表内）"
        }
        parts += if (applyAll) "范围：含番剧/影视/漫画" else "范围：仅 UGC 视频"
        parts += if (stableCdn) "优先稳定线路：开" else "优先稳定线路：关"
        parts += "测速：${speedSummary(speedRaw)}"
        return parts.joinToString("；")
    }

    // ---------------------------------------------------------------- 内部：极简 URL 拆分

    /**
     * 不用 `android.net.Uri`（JVM 单测拿不到），也不用 `java.net.URI`（对畸形 URL 会抛）——
     * 自己做一遍足够用的拆分，坏输入全部降级成「原样返回」。
     */
    internal data class Parts(
        val scheme: String,
        val authority: String,
        val path: String,
        val query: String?,
        val fragment: String?,
    ) {
        fun join(): String = buildString {
            if (scheme.isNotEmpty()) append(scheme).append("://")
            append(authority).append(path)
            if (query != null) append('?').append(query)
            if (fragment != null) append('#').append(fragment)
        }

        fun queryValue(key: String): String? {
            val q = query ?: return null
            return q.split('&').firstNotNullOfOrNull { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) null
                else if (pair.substring(0, eq) == key) pair.substring(eq + 1) else null
            }
        }
    }

    internal fun split(url: String): Parts {
        val hash = url.indexOf('#')
        val fragment = if (hash >= 0) url.substring(hash + 1) else null
        val noFragment = if (hash >= 0) url.substring(0, hash) else url
        val q = noFragment.indexOf('?')
        val query = if (q >= 0) noFragment.substring(q + 1) else null
        val noQuery = if (q >= 0) noFragment.substring(0, q) else noFragment
        val schemeEnd = noQuery.indexOf("://")
        val scheme = if (schemeEnd > 0) noQuery.substring(0, schemeEnd) else ""
        val afterScheme = if (schemeEnd > 0) noQuery.substring(schemeEnd + 3) else noQuery
        val slash = afterScheme.indexOf('/')
        val authority = if (slash >= 0) afterScheme.substring(0, slash) else afterScheme
        val path = if (slash >= 0) afterScheme.substring(slash) else ""
        return Parts(scheme, authority, path, query, fragment)
    }

    /** 取 authority（含端口），取不到返回 null。 */
    internal fun authorityOf(url: String?): String? =
        url?.takeIf { it.isNotEmpty() }?.let { split(it).authority.takeIf { a -> a.isNotEmpty() } }

    /** 从 authority 里剥掉端口，拿到纯 host。 */
    private fun hostOnly(authority: String): String {
        val colon = authority.lastIndexOf(':')
        if (colon <= 0) return authority
        val after = authority.substring(colon + 1)
        return if (after.isNotEmpty() && after.all { it.isDigit() }) authority.substring(0, colon) else authority
    }

    private const val MAX_SPEED_ENTRIES = 20
}
