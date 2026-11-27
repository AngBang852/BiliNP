package com.bilipnp.app.feature.roam

/**
 * 生成简中字幕 —— **真移植**（清单 A 区行 197，上游键 `auto_generate_subtitle`）。
 *
 * ★ 2026-10-30 用户 m00001：菜单里的「生成字幕」从灰字占位改成真开关
 * （键 `roam.subtitle_generate`，见 [gate]）；本策略的判定行/URL 口径不变。
 *
 * ## 上游干了什么（`Sakura2222_BiliRoamingX\app\src\main\java\me\iacn\biliroaming\hook\SubtitleHook.kt`）
 *
 * `:350` 判定行（逐字）：
 * ```kotlin
 * if (subtitles.map { it.lan }.let { "zh-Hant" in it && "zh-CN" !in it }) {
 * ```
 * 命中后 `:351-363` 拿第一条繁中轨，把 URL 追加 `zh_converter=t2cn` 交给服务端做繁转简，
 * 再**伪造一条简中轨**：
 * ```kotlin
 * subtitleItem {
 *     lan = "zh-CN"; lanDoc = "简中（生成）"; lanDocBrief = "简中"
 *     subtitleUrl = targetSubUrl; id = origSub.id + 1; idStr = id.toString()
 * }
 * ```
 * 最后 `:377-380` 把新轨并进 `subtitle.subtitles` 并回写 `param.result`。
 *
 * ## 7.4.0 锚点（dexsql 直读 raw dex 实证，见 `docs\评审-字幕两项-2026-10-15.md` §4.1）
 *
 * - `Lcom/bapis/bilibili/community/service/dm/v1/DMMoss;->dmView(Lcom/bapis/bilibili/community/service/dm/v1/DmViewReq;)Lcom/bapis/bilibili/community/service/dm/v1/DmViewReply;`
 *   —— `classes13.dex`（file_id=12），`public static`，12 opcodes。
 * - `VideoSubtitle.getSubtitlesList()` **有大量 Java 调用者**（`tv/danmaku/biliplayerv2/utils/d` 选轨、
 *   `playerbizcommon/widget/control/PlayerSubtitleWidget` 字幕选择器）⇒ 往列表里加轨**看得见**。
 * - `SubtitleItem` 的 `setLan/setLanDoc/setLanDocBrief/setSubtitleUrl/setId/setIdStr` 与
 *   `VideoSubtitle.addSubtitles(SubtitleItem)` 都是**实例方法**；`newBuilder(X)` / `toBuilder()` / `build()`
 *   也都存在（`build()` 继承自 `com.google.protobuf.GeneratedMessageLite$Builder`）。
 *
 * ## 为什么这里**不做**响应体转换（与上游的差异）
 *
 * 上游在 okhttp parser 处把字幕响应体抓下来做本地繁简转换（`SubtitleHook.kt:393-443`，还带一个
 * 从 `archive.biliimg.com` 下载的词典）。本模块的红线是**不代理、不中转网络**，而 7.4.0 里也
 * 找不到「字幕响应体流经 Java」的锚点（`SubtitleItem.getSubtitleUrl()` 在 Java 侧只有 Builder
 * 内部调用者 ⇒ 正文由 native 取）。所以转换交给**服务端**：URL 上的 `zh_converter=t2cn` 就是
 * 官方给的繁转简开关，与上游用的是同一个参数。
 *
 * 代价要说清楚：本轨的正文质量取决于服务端是否认这个参数；认就得到简体，不认就得到繁体的
 * 一份副本。这是「不引入网络代理」红线下的必然取舍，菜单摘要里也照实写着。
 */
internal object SubtitleInjectPolicy {

    /** 宿主内的语言码（7.4.0 全 18 dex 字符串池里只有 `zh-CN`/`zh-Hant`，**没有 `zh-Hans`**）。 */
    internal const val LAN_HANT = "zh-Hant"
    internal const val LAN_CN = "zh-CN"

    /** 服务端繁转简参数（上游同款）。 */
    internal const val CONVERTER_PARAM = "zh_converter"
    internal const val CONVERTER_VALUE = "t2cn"

    /** 伪造轨的展示名（上游逐字）。 */
    internal const val DOC_CN = "简中（生成）"
    internal const val DOC_CN_BRIEF = "简中"

    /** 宿主类名。 */
    internal const val DM_MOSS_CLASS = "com.bapis.bilibili.community.service.dm.v1.DMMoss"
    internal const val VIDEO_SUBTITLE_CLASS = "com.bapis.bilibili.community.service.dm.v1.VideoSubtitle"
    internal const val SUBTITLE_ITEM_CLASS = "com.bapis.bilibili.community.service.dm.v1.SubtitleItem"
    internal const val METHOD_DM_VIEW = "dmView"

    /** 站点号（[com.bilipnp.app.core.framework.HookRegistry] 登记用）。 */
    internal const val SITE = 49

    internal const val SIG_DM_VIEW = "roam.subtitle_hans(DMMoss.dmView)"

    internal const val TITLE = "生成简中字幕"
    internal const val SUMMARY =
        "只有繁体字幕时，追加一条简中轨（URL 加 zh_converter=t2cn 由服务端繁转简）；不做本地词典、不代理网络"

    /**
     * site49 的装载门（**纯逻辑，便于单测**）。
     *
     * 2026-10-30 用户 m00001「生成字幕加开关」：新键 `roam.subtitle_generate` 与老的
     * `roam.subtitle_force_hans` **取 OR** ——
     * ① 上游 `auto_generate_subtitle` 的「生成」侧由新开关承担；
     * ② 老用户只开了强制简中的配置升级后行为不变（OR 而不是替换）。
     */
    internal fun gate(generate: Boolean, forceHans: Boolean): Boolean = generate || forceHans

    private val CONVERTER_RE = Regex("(\\?|&)" + CONVERTER_PARAM + "=")

    /**
     * 上游判定行（`SubtitleHook.kt:350`）：有繁中、且没有简中 → 才补。
     *
     * 反过来「只有简中」或「繁简都有」都不动 —— 前者无需生成，后者用户已经能选简中。
     */
    internal fun needsInjection(lans: List<String>): Boolean =
        LAN_CN !in lans && LAN_HANT in lans

    /** 取第一条繁中轨的下标（上游 `first { it.lan == "zh-Hant" }`）；没有则 -1。 */
    internal fun pickHantIndex(lans: List<String>): Int = lans.indexOf(LAN_HANT)

    /** 伪造轨的 id（上游 `origSub.id + 1`）。 */
    internal fun nextId(id: Long): Long = id + 1

    /** 伪造轨的 idStr（上游 `id.toString()`，取的是**加一后**的 id）。 */
    internal fun nextIdStr(id: Long): String = nextId(id).toString()

    /**
     * 给 URL 追加 `zh_converter=t2cn`（等价 `Uri.parse(url).buildUpon().appendQueryParameter(...)`）。
     *
     * 三条口径：
     * 1. **幂等**：已经带了这个参数就原样返回（重复注入、用户自己贴的 URL 都不会变成两个参数）。
     * 2. **片段要留在最后**：`…?a=1#frag` → `…?a=1&zh_converter=t2cn#frag`（与 `Uri` 的拼法一致）。
     * 3. 空串原样返回（拿不到 URL 时由调用方放弃注入，不在这里造垃圾）。
     */
    internal fun withConverter(url: String): String {
        if (url.isEmpty()) return url
        if (hasConverter(url)) return url
        val hash = url.indexOf('#')
        val head = if (hash >= 0) url.substring(0, hash) else url
        val tail = if (hash >= 0) url.substring(hash) else ""
        val sep = if (head.contains('?')) '&' else '?'
        return "$head$sep$CONVERTER_PARAM=$CONVERTER_VALUE$tail"
    }

    internal fun hasConverter(url: String): Boolean = CONVERTER_RE.containsMatchIn(url)

    /** 一行摘要（菜单行 subtitle / 启动日志）。 */
    internal fun describe(active: Boolean): String =
        if (active) "已启用：有繁中无简中时补一条「$DOC_CN」轨" else "未启用"

    /**
     * 带运行状态的摘要：把「本条视频观察到什么」也写出来。
     *
     * 菜单是每次进设置页重建的，所以这里读的是**上一条播过的视频**的观察结果 ——
     * 文案里写「本条」是站在播放器视角；在设置页看到的是「最近一条」。
     */
    internal fun describe(active: Boolean, observed: Boolean, zhCnSeen: Boolean): String = when {
        !active -> "未启用"
        !observed -> "已启用：有繁中无简中时补一条「$DOC_CN」轨（还没进过视频）"
        zhCnSeen -> "已启用：最近一条视频有 zh-CN 轨（宿主的或本模块补的）"
        else -> "已启用：最近一条视频没有 zh-CN 轨，未补轨"
    }
}
