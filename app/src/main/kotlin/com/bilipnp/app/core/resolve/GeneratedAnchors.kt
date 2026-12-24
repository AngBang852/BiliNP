// GENERATED FILE — DO NOT EDIT.
// Source: anchors/anchors.json
// Regenerate: python tools/gen_anchors.py
package com.bilipnp.app.core.resolve

/**
 * 锚点表（由 `tools/gen_anchors.py` 从 `anchors/anchors.json` 生成）。
 *
 * 不要手改本文件：下次生成会被覆盖。新增/调整锚点请改 JSON 后重新生成，
 * 并用 `python tools/gen_anchors.py --check` 确认工作区一致。
 */
object GeneratedAnchors {

    const val SPEC_VERSION = 1

    val ALL: List<AnchorSpec> = listOf(
        AnchorSpec(
            id = "adblock.splash.model",
            feature = "adblock",
            site = 0,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo", method = "isValid", paramCount = 0, returnType = "boolean", note = "9.20+：dexsql 实测 isValid()Z 在位，开屏选片模型继任者"),
                AnchorCandidate("tv.danmaku.bili.ui.splash.ad.model.Splash", method = "isValid", paramCount = 0, returnType = "boolean", note = "7.4.0：9.18 起该类消失，留作旧宿主兜底"),
            ),
        ),
        AnchorSpec(
            id = "adblock.splash.strategy",
            feature = "adblock",
            site = 55,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("tv.danmaku.bili.splash.ad.model.SplashShowStrategy", method = "isEmptyAd", paramCount = 0, returnType = "boolean", note = "9.20+：无 ui 段；isEmptyAd()Z 为 true = 该策略无广告"),
            ),
        ),
        AnchorSpec(
            id = "adblock.splash.manager",
            feature = "adblock",
            site = 172,
            kind = AnchorSpec.Kind.METHOD,
            critical = true,
            candidates = listOf(
                AnchorCandidate("tv.danmaku.bili.splash.ad.core.SplashManager", method = "a", paramCount = 2, paramTypes = listOf("boolean", "SplashSource"), isStatic = true, note = "9.21：冷启动/深链/热启动三源汇聚的静态选片方法（返回 SplashOrder）"),
            ),
        ),
        AnchorSpec(
            id = "quality.svc",
            feature = "quality",
            site = 0,
            kind = AnchorSpec.Kind.CLASS,
            candidates = listOf(
                AnchorCandidate("com.bilibili.playerbizcommon.features.quality.PlayerQualityService", note = "7.4/9.18：9.20 整类移除，画质面板改 playerbizcommonv2 Compose 组件"),
            ),
        ),
        AnchorSpec(
            id = "roam.speed.player",
            feature = "roam",
            site = 60,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bilibili.player.tangram.basic.PlaySpeedManagerImpl", method = "a", paramCount = 0, returnType = "float", note = "9.20+：a()F 当前倍速；b(F,Continuation) 设置倍速"),
                AnchorCandidate("tv.danmaku.biliplayerimpl.core.r0", method = "u8", note = "7.4：9.20 无同形方法，保留旧名兜底"),
            ),
        ),
        AnchorSpec(
            id = "adblock.under_player.service",
            feature = "adblock",
            site = 170,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bilibili.ship.theseus2.ugc.ad.AndroidUnderPlayerAdService", method = "showAdContainer", paramCount = 0, note = "9.21/9.24：播放器下方广告容器开关；返回 void，拦截后容器不显示"),
                AnchorCandidate("com.bilibili.ship.theseus.ugc.ad.DetailAdService", method = "showAdContainer", paramCount = 0, returnType = "void", note = "9.25：AndroidUnderPlayerAdService 主类被 R8 改名/重构（9.25 该类不再实现 en8、无 showAdContainer），实际实现类为 DetailAdService（implements AdUpperBridge），showAdContainer() = 容器 setVisibility(VISIBLE)，拦截返回 null 即不显示"),
            ),
        ),
        AnchorSpec(
            id = "adblock.pause.h0",
            feature = "adblock",
            site = 171,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService", method = "i0", paramCount = 1, returnType = "void", note = "9.25：暂停页流程入口 startPausedPageFlow(PauseTriggerSource)；9.24 的 h0 位移到 i0，9.25 的 h0 是同名 boolean(byte[]) 干扰项"),
                AnchorCandidate("com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService", method = "h0", paramCount = 1, note = "9.21/9.24：暂停页流程入口；返回类型原代码未校验，锚点也不声明"),
            ),
        ),
        AnchorSpec(
            id = "adblock.pause.e0",
            feature = "adblock",
            site = 171,
            kind = AnchorSpec.Kind.METHOD,
            critical = true,
            candidates = listOf(
                AnchorCandidate("com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService", method = "f0", paramCount = 1, returnType = "boolean", note = "9.25：暂停页展示判定（static boolean f0(b)）；9.24 的 e0 位移到 f0"),
                AnchorCandidate("com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService", method = "e0", paramCount = 1, returnType = "boolean", note = "9.21/9.24：暂停页展示判定；拦截后返回 false"),
            ),
        ),
        AnchorSpec(
            id = "roam.comment.moss.add",
            feature = "roam",
            site = 110,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bapis.bilibili.main.community.reply.v1.ReplyMoss", method = "addReply", paramCount = 2, paramTypes = listOf("AddReplyReq", "MossResponseHandler"), note = "9.21：Java 版发布入口；第 2 参是响应 handler，拦截后包代理观察 onNext"),
            ),
        ),
        AnchorSpec(
            id = "roam.comment.kreply.add",
            feature = "roam",
            site = 110,
            kind = AnchorSpec.Kind.METHOD,
            critical = true,
            candidates = listOf(
                AnchorCandidate("com.bapis.bilibili.main.community.reply.v1.KReplyMoss", method = "addReply", paramCount = 2, paramTypes = listOf("KAddReplyReq", "Continuation"), note = "9.21：UI 实际走的 Kotlin 版；suspend 返回 COROUTINE_SUSPENDED，响应靠 KAddReplyResp 构造器观察"),
            ),
        ),
        AnchorSpec(
            id = "search.square.model",
            feature = "adblock",
            site = 64,
            kind = AnchorSpec.Kind.METHOD,
            critical = true,
            candidates = listOf(
                AnchorCandidate("com.bilibili.search2.api.SearchSquareType", method = "getList", paramCount = 0, returnType = "java.util.List", note = "9.21：热搜/发现都读这个 getList；按 type=trending/recommend 清空"),
            ),
        ),
        AnchorSpec(
            id = "search.referral.model",
            feature = "adblock",
            site = 60,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bilibili.search2.api.SearchReferral", method = "getList", paramCount = 0, returnType = "java.util.List", note = "9.21：猜你想搜列表；清空即移除发现 feed"),
            ),
        ),
        AnchorSpec(
            id = "search.words.sync",
            feature = "adblock",
            site = 61,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bapis.bilibili.app.interfaces.v1.SearchMoss", method = "executeDefaultWords", paramCount = 1, note = "9.21：默认词同步入口；返回 DefaultWordsReply，拦截后返回 getDefaultInstance()"),
            ),
        ),
        AnchorSpec(
            id = "search.words.async",
            feature = "adblock",
            site = 62,
            kind = AnchorSpec.Kind.METHOD,
            candidates = listOf(
                AnchorCandidate("com.bapis.bilibili.app.interfaces.v1.SearchMoss", method = "defaultWords", paramCount = 2, paramTypes = listOf("DefaultWordsReq", "MossResponseHandler"), note = "9.21：默认词异步入口；拦截后把 handler 换成丢弃 onNext 的代理"),
            ),
        ),
    )

    private val byId: Map<String, AnchorSpec> = ALL.associateBy { it.id }

    fun get(id: String): AnchorSpec? = byId[id]

    /** 按 feature 取本功能的锚点（适配体检页按功能分组显示）。 */
    fun of(feature: String): List<AnchorSpec> = ALL.filter { it.feature == feature }
}
