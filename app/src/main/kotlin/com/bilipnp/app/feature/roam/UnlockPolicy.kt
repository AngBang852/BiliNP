package com.bilipnp.app.feature.roam

/**
 * 批次8 · A 区（解锁/解析类）纯逻辑层。
 *
 * 本文件**不含任何 Android / Xposed 依赖**，全部是可在 JVM 上直接单测的判定逻辑；
 * 装钩层见 `UnlockFeature.kt`（核心解锁/解析服务器/其它地区搜索/添加分区/泰区评论）
 * 与 `DownloadRightsFeature.kt`（下载权限・下载限速・小窗・试看清晰度）。
 *
 * ## 上游语义（逐行核对，源：`逆向\哔哩哔哩\jadx-biliroaming\sources\biliroaming\`）
 * - `C0264m0.java:368`：模块入口读 `main_func` 与四个服务器键
 *   `hk_server` / `th_server` / `tw_server` / `cn_server`；
 *   **任一服务器非空才算「启用番剧解锁」**，否则提示「未启用番剧解锁功能，请检查解析服务器设置」（:369-371）。
 * - `C0331p1.java:454`：请求带 `area` / `access_key` / `appkey` / `build` / `mobi_app` / `platform`；
 *   `:947`：泰区分支用 `th_server` + `access_key` + `mobi_app=bstar_a` + `build=1080003`。
 * - `R0.java:462/2493`：`search_area_bangumi || search_area_movie` 才动搜索；
 *   `R0.java:2055/2108/2684` 里这两个键**还要求 `hidden`（启用隐藏功能）才生效**。
 * - `C0122fb.java:40/65/85`：`add_bangumi` / `add_movie` / `add_korea` 三个独立分支。
 * - `C0331p1.java:1032/1038`、`C0527y0.java:90`：`force_th_comment` 改写 `rights` / `allow_comment`
 *   —— 上游自己把它归为**调试用途**（本模块保留同样的定位，不进默认推荐清单）。
 *
 * ## 本模块的刻意约束
 * 1. **不内置任何第三方解析服务器**：服务器与访问密钥只能用户自己填，默认空 ⇒ 链路整体不激活。
 * 2. **访问密钥永不落日志**：只有 [maskAccessKey] 的掩码形态允许出现在日志/UI 摘要里。
 * 3. **服务器地址只接受 http/https**：`file://` / `content://` / `javascript:` 一类一律判非法
 *    （否则等于把请求目标交给任意 scheme）。
 */
internal object UnlockPolicy {

    /** 上游四个服务器键（`C0264m0.java:368`），顺序固定为 港/泰/台/陆 以便 UI 稳定展示。 */
    internal val AREAS: List<String> = listOf("hk", "th", "tw", "cn")

    /** 中文区名（仅用于设置页展示与日志，不参与判定）。 */
    internal val AREA_LABELS: Map<String, String> = mapOf(
        "hk" to "港区",
        "th" to "泰区",
        "tw" to "台区",
        "cn" to "大陆",
    )

    /** 上游 `mobi_app` / `build`：泰区走 `bstar_a` + `1080003`，其余走默认（`C0331p1.java:947`）。 */
    internal const val TH_MOBI_APP = "bstar_a"
    internal const val TH_BUILD = "1080003"
    internal const val DEFAULT_MOBI_APP = "android"
    internal const val DEFAULT_BUILD = "1001310"

    internal const val SCHEME_HTTP = "http"
    internal const val SCHEME_HTTPS = "https"

    /** 与 `Prefs.MAX_STRING_LEN` 一致：超长值写不进去，校验必须先拦住。 */
    internal const val MAX_SERVER_LEN = 1000

    /** 访问密钥掩码后保留的前后字符数。 */
    internal const val MASK_HEAD = 4
    internal const val MASK_TAIL = 2

    internal const val MSG_NO_SERVER = "未设置解析服务器"
    internal const val MSG_BAD_SCHEME = "解析服务器必须以 http:// 或 https:// 开头"
    internal const val MSG_TOO_LONG = "解析服务器地址过长"
    internal const val MSG_BAD_CHARS = "解析服务器地址不能包含空白字符"

    /** 一个服务器地址的校验结果：`ok=true` 时 [url] 为归一后的地址（去首尾空白）。 */
    internal data class ServerVerdict(val ok: Boolean, val url: String?, val message: String?)

    /**
     * 校验单个解析服务器地址（用户可留空 = 不启用该区）。
     *
     * @param raw 用户输入原文；空白/空串 ⇒ 合法的“未设置”（ok=false，但 [ServerVerdict.message] 是可读提示）
     */
    internal fun validateServer(raw: String?): ServerVerdict {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ServerVerdict(false, null, MSG_NO_SERVER)
        if (trimmed.any { it.isWhitespace() }) return ServerVerdict(false, null, MSG_BAD_CHARS)
        if (trimmed.length > MAX_SERVER_LEN) return ServerVerdict(false, null, MSG_TOO_LONG)
        if (!hasHttpScheme(trimmed)) return ServerVerdict(false, null, MSG_BAD_SCHEME)
        return ServerVerdict(true, trimmed, null)
    }

    /** scheme 判定：大小写不敏感，且必须紧跟 `://`（`httpx://` 不算）。 */
    internal fun hasHttpScheme(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("$SCHEME_HTTP://") || lower.startsWith("$SCHEME_HTTPS://")
    }

    /**
     * 取已生效的服务器表：只保留 [validateServer] 通过的项。
     *
     * @param servers 区域 → 原始地址（来自 `Prefs.string(K_ROAM_*_SERVER)`）
     */
    internal fun activeServers(servers: Map<String, String?>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (area in AREAS) {
            val v = validateServer(servers[area])
            if (v.ok && v.url != null) out[area] = v.url
        }
        return out
    }

    /**
     * 解锁链路是否激活：对齐上游 `C0264m0.java:368` —— `main_func` 开 **且** 至少一个服务器有效。
     *
     * 这是「开关开了但没填服务器 ⇒ 不做事」的形式化，避免用户以为开了就有用。
     */
    internal fun unlockActive(mainFunc: Boolean, servers: Map<String, String?>): Boolean =
        mainFunc && activeServers(servers).isNotEmpty()

    /** 某区是否可用（该区服务器有效 且 总闸开）。 */
    internal fun areaUsable(area: String, mainFunc: Boolean, servers: Map<String, String?>): Boolean =
        mainFunc && validateServer(servers[area]).ok

    /**
     * 其它地区搜索是否生效。
     *
     * 上游 `R0.java:2055/2108/2684` 在这些键之外**还要求 `hidden`（启用隐藏功能）**，
     * 这里如实反映：`searchEnabled = (bangumi || movie) && hidden`。
     */
    internal fun searchAreaEnabled(bangumi: Boolean, movie: Boolean, hidden: Boolean): Boolean =
        (bangumi || movie) && hidden

    /** 添加分区是否生效（三个键任一，且总闸开）。 */
    internal fun addAreaEnabled(addBangumi: Boolean, addMovie: Boolean, addKorea: Boolean, mainFunc: Boolean): Boolean =
        mainFunc && (addBangumi || addMovie || addKorea)

    /** 访问密钥掩码：`abcd…yz`；太短则全掩。**唯一允许进日志的形态**。 */
    internal fun maskAccessKey(raw: String?): String {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return ""
        if (key.length <= MASK_HEAD + MASK_TAIL) return "*".repeat(key.length)
        return key.take(MASK_HEAD) + "…" + key.takeLast(MASK_TAIL)
    }

    /** 是否要往请求里塞访问密钥：空白不算。 */
    internal fun shouldInjectAccessKey(raw: String?): Boolean = !raw?.trim().isNullOrEmpty()

    /**
     * 泰区评论弹幕强开（`force_th_comment`）的生效条件。
     *
     * 上游把它标为**调试用途**：它绕过 `rights.allow_comment = "0"`（`C0527y0.java:90`），
     * 对普通用户只会造成“这条番剧本来不让评论、你却强行开了”的怪异现象，
     * 所以本模块同样要求**总闸开 + 该键开**，并在 UI 摘要里如实标注「调试用途」。
     */
    internal fun forceThComment(enabled: Boolean, mainFunc: Boolean): Boolean = enabled && mainFunc

    // ------------------------------------------------------------------
    // 下载权限 / 小窗（同属 A 区，锚点见 7.4.0 实证）
    // ------------------------------------------------------------------

    /** 7.4.0 番剧详情「是否可下载」判定入口（`smali15\com\bilibili\bangumi\ui\page\detail\helper\i.smali:166`）。 */
    internal const val BANGUMI_RIGHTS_HELPER = "com.bilibili.bangumi.ui.page.detail.helper.i"

    /** 上面那个类的判定方法名（`public static G(BangumiUniformSeason)Z`）。 */
    internal const val BANGUMI_RIGHTS_METHOD = "G"

    /** 7.4.0 UGC 侧「是否可下载」读取点（`smali10\tv\danmaku\bili\videopage\data\view\model\BiliVideoDetail.smali:507`）。 */
    internal const val UGC_DETAIL_CLASS = "tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail"

    /** 上面那个类的读取方法名。 */
    internal const val UGC_CAN_DOWNLOAD_METHOD = "canDownload"

    /** 小窗（MINIPLAYER）在宿主 `PlayConfig$PlayMenuConfig` 里的枚举常量名（上游按对象比较）。 */
    internal const val MINI_PLAY_TYPE = "MINIPLAYER"

    /**
     * 下载权限：**只放行，不夺权** —— 宿主自己说能下就照旧（`hostAllows`），
     * 开关开着才把「下载」按钮从灰变亮。
     */
    internal fun downloadAllowed(on: Boolean, hostAllows: Boolean): Boolean = hostAllows || on

    /**
     * 小窗权限：上游 `C0161h6.java:1032` 要求 `main_func && allow_mini_play`，
     * 且**只有当被构造的菜单类型就是 `MINIPLAYER` 时**才把「可用」位置真。
     */
    internal fun miniPlayForced(mainFunc: Boolean, miniPlayOn: Boolean, typeName: String?): Boolean {
        if (!mainFunc || !miniPlayOn) return false
        val name = typeName ?: return false
        return name == MINI_PLAY_TYPE || name.endsWith(".$MINI_PLAY_TYPE")
    }

    /** 设置页摘要串（服务器表 + 密钥掩码），**不含任何完整地址以外的敏感值**。 */
    internal fun summary(servers: Map<String, String?>, accessKey: String?): String {
        val active = activeServers(servers)
        if (active.isEmpty()) return MSG_NO_SERVER
        val parts = active.map { (area, _) -> AREA_LABELS[area] ?: area }
        val key = maskAccessKey(accessKey)
        return if (key.isEmpty()) parts.joinToString("、") else parts.joinToString("、") + " · 密钥 $key"
    }

    /** 日志友好串：只记「哪几个区有效」「是否带密钥」，绝不记地址与密钥正文。 */
    internal fun describe(mainFunc: Boolean, servers: Map<String, String?>, accessKey: String?): String {
        val active = activeServers(servers).keys.sorted()
        return "main=$mainFunc areas=${active.joinToString(",").ifEmpty { "none" }} " +
            "key=${if (shouldInjectAccessKey(accessKey)) "yes" else "no"}"
    }
}
