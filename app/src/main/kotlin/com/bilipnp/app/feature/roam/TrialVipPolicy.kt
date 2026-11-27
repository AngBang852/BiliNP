package com.bilipnp.app.feature.roam

/**
 * 「无限试用会员画质」的策略层 —— 对齐 **bili-hook**（`yylsping/bili-hook`，MIT）的实现路线。
 *
 * ## 为什么换路线（2026-10-30 用户指正）
 *
 * 用户：「无限试用会员画质不是这个模块的功能么？https://github.com/yylsping/bili-hook 是不是一种实现？」
 *
 * 我第一版按 BiliRoamingX 的 `TrialQualityPatch.makeVipFree` 做（改 playurl 响应的
 * `needVip`/`vipFree`）。**这条路在 7.4.0 上不成立**，dex 实证：
 *
 * - `StreamInfo.getNeedVip()` 的读取点**不在 playurl 响应消费侧**，而在
 *   `Lcom/bilibili/lib/media/resolver/resolve/implment/{a,d,f};` 与
 *   `Lcom/bilibili/cheese/playerv2/resolver/PUGVDefaultResolver;`、
 *   `Lcom/bilibili/bangumi/player/resolver/OGVResolver;` 这些 **PlayIndex 构造器**里
 *   （`PlayIndex.t:Z` 就是 needVip 的落点，见 `implment/a;->e(...)` 的 smali：`iput-boolean v4, v3, PlayIndex;->t:Z`）。
 * - 也就是说，就算把响应里的 `needVip` 改成 false，**解析器已经用自己那份 StreamInfo 建过 PlayIndex 了**
 *   （或者反过来：改响应时解析器还没跑，但解析器读的是同一个不可变 protobuf 实例，看似可行）。
 *   真正稳的着力点不是「改 protobuf 字段」，而是 bili-hook 选的**请求侧 + 解析参数侧**。
 *
 * ## bili-hook 的做法（`BiliHook.java` 740 线，逐条对齐）
 *
 * 1. **记住面板选档**（`hookPremiumQualitySwitch`）：
 *    `PlayerQualityService#q2(I,String)` 与 `#j2(I,String)` 的 `before` 钩子里
 *    `rememberRequestedPremiumQuality(arg0)`；列表项回调 `quality.j$d#a(p,Z)` 里
 *    `Reflect.callMethod(p, "b")` → `getIntField(PlayIndex, "mQuality")`。
 * 2. **请求改写**（`setQn` / `setFourk`，八个 request 类）：
 *    `desiredPremiumQuality >= 112 && isLoggedIn()` 时把 `qn` 换成目标档；
 *    `>= 120` 时 `setFourk(true)`。
 * 3. **UGC 解析器改写**（`hookUgcResolverQuality`）：
 *    - `tv.danmaku.video.resolver.c#resolveMediaResource(Context, IResolveParams)` 的 before 里
 *      `IResolveParams.setRealQuality(desired)`；
 *    - `tv.danmaku.video.resolver.c#f(JJJIIII…String…)` 13 参重载，`setArg(2, desired)`。
 * 4. **VIP 谓词全局伪造**（`hookVip`）：`VipUserInfo/VipExtraUserInfo#isEffectiveVip` 直接 `setResult(true)`。
 *    ⚠ 本模块**不照搬**这一条 —— 见下方「刻意偏离」。
 * 5. **提示文案纠正**（`hookPremiumQualityToast`）：`PlayerToast$Builder#setExtraString` 里把
 *    「成功切换至4K / 1080P 高码率」改成「服务端未返回所选会员画质，已保持当前实际画质」。
 * 6. **降级判断**（`hasPlayableDashQuality`）：从 `MediaResource` 里读 DASH 索引，
 *    判断目标档**是否真的有 URL** —— 这就是「视频没有这个画质」的检测点。
 *
 * ## 与 bili-hook 的差异（如实）
 *
 * - **VIP 谓词只在决策帧内伪造**（本模块既有 INV-3 红线），不全局 `setResult(true)`。
 *   bili-hook 是全局伪造：那会让宿主里所有 VIP 门控 UI 读到假 true。
 * - bili-hook 的 7.42.0 路线（`PremiumQualityState` 三段式事务 + `QualityDecisionScope`）
 *   依赖 7.42.0 的类名（`bangumi.ui.page.detail.playerV2.widget.quality.l`），7.4.0 不存在，
 *   本模块不实现。
 * - `PlayerToast$Builder` 在 7.4.0 叫 `tv.danmaku.biliplayerv2.widget.toast.PlayerToast`
 *   （**没有** `$Builder` 内部类，dexsql 实证），所以提示改写挂在 `PlayerToast#setExtraString`。
 *
 * ## 7.4.0 锚点（dexsql 直读 18 dex）
 *
 * | 用途 | 锚点 |
 * |---|---|
 * | 面板选档 | `com.bilibili.playerbizcommon.features.quality.PlayerQualityService#q2(ILjava/lang/String;)V` |
 * | 列表项档位 | `…quality.p#b()Lcom/bilibili/lib/media/resource/PlayIndex;` → `PlayIndex.b:I` |
 * | 请求改写 | `app.playurl.v1.PlayViewReq{,$Builder}#setQn/#setFourk` 等 8 个类 |
 * | UGC 解析器 | `tv.danmaku.video.resolver.b#resolveMediaResource(Context, IResolveParams)` |
 * | 降级检测 | `PlayIndex` 里 `b:I`（档位）+ `k:Ljava/lang/String;`（URL） |
 * | 提示改写 | `tv.danmaku.biliplayerv2.widget.toast.PlayerToast#setExtraString(String,String)` |
 *
 * ⚠ **`j2` 在 7.4.0 不存在**（只有 `q2`），`IResolveParams` 也没有 `setRealQuality`
 * （dexsql：该类只有 `getFrom/getKey/u` 三个方法）⇒ bili-hook 那两条在 7.4.0 上本来就会
 * 静默失败（它自己用 `try/catch` 吞掉）。本模块如实登记 MISSED，不假装装上了。
 */
internal object TrialVipPolicy {

    /**
     * 菜单标题。
     *
     * ★ 2026-10-30 用户：「无限试用会员画质改名为开启会员画质」。
     *   「无限试用」原本是老清单里的措辞（`biliroaming_trial_vip_quality_title`），
     *   但它实际做的是「让会员档能在客户端播」，叫「开启会员画质」更贴合，也避免与
     *   「去除免费试看会员画质提示」那项混为一谈。
     */
    internal const val TITLE = "开启会员画质"
    internal const val SUMMARY =
        "伪装 VIP + 请求提档（不是改试看次数）：面板选 1080P 高码率及以上时把请求 qn 提上去，" +
            "并把会员流的 needVip 标成免费（UGC）、番剧解析器在 VIP 窗口内跑（PGC）。" +
            "能否真的下发该档位取决于服务端；服务端降级时提示会被改成「服务端未返回所选会员画质」"

    internal const val KEY = "roam.trial_vip_quality"

    /** 会员档下限（bili-hook `PREMIUM_QUALITY_MIN = 112`）。 */
    internal const val PREMIUM_QUALITY_MIN = 112

    /** 4K 及以上要 `fourk=true`（bili-hook `>= 120`）。 */
    internal const val FOURK_MIN = 120

    internal const val UGC_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    internal const val UGC_REQ = "com.bapis.bilibili.app.playurl.v1.PlayViewReq"
    internal const val PGC_MOSS = "com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss"
    internal const val PGC_REQ = "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq"

    internal const val METHOD_PLAY = "playView"
    internal const val METHOD_COMIC = "playViewComic"


    /** 画质列表项（`p` 的 `b()` 返回 `PlayIndex`）。 */
    internal const val LIST_ITEM = "com.bilibili.playerbizcommon.widget.function.quality.p"

    /** 提示改写点（7.4.0 没有 `PlayerToast$Builder`）。 */
    internal const val PLAYER_TOAST = "tv.danmaku.biliplayerv2.widget.toast.PlayerToast"
    internal const val METHOD_EXTRA_STRING = "setExtraString"
    internal const val EXTRA_TITLE = "extra_title"

    /** 服务端没给所选档时的替代文案（bili-hook 原文）。 */
    internal const val TOAST_FALLBACK = "服务端未返回所选会员画质，已保持当前实际画质"

    internal const val SIG_REMEMBER = "roam.trial_vip(PlayerQualityService.q2)"
    internal const val SIG_UGC = "roam.trial_vip(PlayURLMoss.playView reply)"
    internal const val SIG_PGC = "roam.trial_vip(pgc.PlayURLMoss.playView reply)"
    internal const val SIG_PGC_COMIC = "roam.trial_vip(pgc.PlayURLMoss.playViewComic reply)"

    /** 「会员音频」用同一批 playurl 方法，但签名必须与画质区分开（HookRegistry 按 sig 做 id）。 */
    internal const val SIG_UGC_AUDIO = "roam.member_audio(PlayURLMoss.playView reply)"
    internal const val SIG_PGC_AUDIO = "roam.member_audio(pgc.PlayURLMoss.playView reply)"
    internal const val SIG_PGC_COMIC_AUDIO = "roam.member_audio(pgc.PlayURLMoss.playViewComic reply)"
    internal const val SIG_QN = "roam.trial_vip(request.setQn)"
    internal const val SIG_RESOLVER = "roam.trial_vip(resolver.setRealQuality:absent)"
    internal const val SIG_OGV_RESOLVER = "roam.trial_vip(OGVResolver.fromPlayViewReply)"
    internal const val SIG_TOAST = "roam.trial_vip(PlayerToast.setExtraString)"

    /** 纯逻辑：这一帧要不要伪造 VIP（用户选了会员档才算，平时番剧页不该看到假会员）。 */
    internal fun shouldFrameVip(desired: Int): Boolean = desired >= PREMIUM_QUALITY_MIN

    /**
     * 这条 DASH 流是否需要被「标成免费」。
     *
     * 这是 **BiliRoamingX 那条路线**（`TrialQualityPatch.makeVipFree`）的判定行，
     * 保留为纯函数 + 单测：它在 7.4.0 上**不作为主路线**（理由见文件头），
     * 但判定语义本身没错，将来若要补响应侧改写可以直接用。
     */
    internal fun needMark(hasDashVideo: Boolean, needVip: Boolean): Boolean = hasDashVideo && needVip

    /**
     * 面板选到的档是否该被记住为「会员档请求」。
     *
     * bili-hook：`quality >= 112 ? quality : 0` —— 低于 112 一律当「没选」，写 0。
     */
    internal fun rememberValue(quality: Int): Int = if (quality >= PREMIUM_QUALITY_MIN) quality else 0

    /** 该不该改写 `qn`（bili-hook：`desired >= 112 && 已登录`）。 */
    internal fun shouldRewriteQn(desired: Int, loggedIn: Boolean): Boolean =
        desired >= PREMIUM_QUALITY_MIN && loggedIn

    /** 该不该 `fourk=true`（bili-hook：`desired >= 120 && 已登录`）。 */
    internal fun shouldSetFourk(desired: Int, loggedIn: Boolean): Boolean =
        desired >= FOURK_MIN && loggedIn

    /**
     * 提示文案该不该改。
     *
     * bili-hook：只在「真实 VIP 观测过 且 实际不是 VIP」且文案含「成功切换至4K/1080P 高码率」时改。
     * 这里把文案判定收敛成纯函数（key 必须是 `extra_title`）。
     */
    internal fun shouldPatchToast(
        key: String?,
        message: String?,
        realVipObserved: Boolean,
        realVipEffective: Boolean,
    ): Boolean {
        if (key != EXTRA_TITLE) return false
        if (!realVipObserved || realVipEffective) return false
        val m = message ?: return false
        return m.contains("成功切换至4K") || m.contains("成功切换至1080P 高码率")
    }

    /** 一行摘要（菜单行 / 启动日志）。 */
    internal fun describe(switchOn: Boolean, desired: Int, served: Int): String = when {
        !switchOn -> "未启用"
        desired <= 0 -> "已启用：在播放器画质面板选一个会员档（1080P 高码率及以上）即生效"
        served > 0 && served < desired -> "已启用：目标 qn=$desired，服务端下发 qn=$served（已降级）"
        else -> "已启用：目标 qn=$desired"
    }

    /** 版本差异说明（测试守护关键词）。 */
    internal fun versionNote(): String =
        "路线对齐 bili-hook（请求侧 setQn/setFourk + 解析器 realQuality），不改 playurl 响应；" +
            "j2 与 IResolveParams.setRealQuality 在 7.4.0 不存在（如实 MISSED）；" +
            "VIP 谓词只在决策帧内伪造，不全局 setResult(true)；不移植 7.42.0 的 PremiumQualityState。"
}
