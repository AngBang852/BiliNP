package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 去广告/净化的**总装配** + 非推荐/非评论域的薄委托（2026-12-31 第二轮：按域拆出
 * [AdblockFeedHooks]（推荐流 / 详情页 / 更新弹窗）与 [AdblockCommentHooks]（评论 / KReplyMoss / 评论内搜索链））。
 *
 * 本类只剩：install（总装配，**调用顺序即依赖，别乱动**）、installSplash（薄委托 → [AdblockSplash]）、
 * site41 / site43 / site45 / site46 / site57 五个纯委托（各自实现在独立 Feature 里）。
 * 原 AdblockFeature 仍保留对外入口 `install` / `installSplash` 的薄委托（见其文件头）。
 */
internal object AdblockSites {

    // 开屏净化子系统整体在 AdblockSplash.kt（开屏四类模型/入口的类名与站点号收在 [SplashAdPaths]）。
    private const val F = AdblockSplash.F

    fun installSplash(xp: IHookBridge, cl: ClassLoader) = AdblockSplash.installSplash(xp, cl)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        // 开屏净化：2026-11-06 起由 [installSplash] 统一装（早装 + 四条路径 + 幂等），
        // 这里只是兜底重试 —— 早装成功时它直接返回，不会重复注册。
        installSplash(xp, cl)
        // ---- 推荐流 / 详情页（AdblockFeedHooks）----
        AdblockFeedHooks.site1RelatesList(xp, cl)
        AdblockFeedHooks.site2RelatesFeedList(xp, cl)
        AdblockFeedHooks.site3ViewReplyCm(xp, cl)
        AdblockFeedHooks.site7ViewUniteMissed()
        AdblockFeedHooks.site8UpperAdViews(xp, cl)
        AdblockFeedHooks.site9PegasusParser(xp, cl)
        AdblockFeedHooks.site12Honor(xp, cl)
        AdblockFeedHooks.site13LiveOrder(xp, cl)
        // ---- 评论域（AdblockCommentHooks）----
        AdblockCommentHooks.siteComments(xp, cl)
        // ★ 2026-12-04：site19 原来**没有任何调用点** —— `adblock.word_search`
        //   （屏蔽评论内的「关键词搜索」行内链接）菜单能点、钩子从未装上，
        //   开关完全无效。补在这里；锚点不在就如实登记 MISSED，不影响别的站点。
        AdblockCommentHooks.site19CommentWordSearch(xp, cl)
        // ---- 详情页其余 + 更新弹窗（AdblockFeedHooks）----
        AdblockFeedHooks.site18ViewReplyExtras(xp, cl)
        AdblockFeedHooks.site20RemoveCmdDms(xp, cl)
        AdblockFeedHooks.site21BlockUpdate(xp, cl)
        // ---- 独立 Feature 的薄委托 ----
        site41DmFeedback(xp, cl)
        // ★ 2026-12-04：site43/44 同样从未被调用 —— 「按类型净化搜索结果」整条链
        //   （同步改返回值 + 异步代理 handler）一直没有装钩，开关无效。补在这里。
        site43SearchPurify(xp, cl)
        site45SearchPurifyPage(xp, cl)
        site46BangumiAds(xp, cl)
        // site57-61：净化搜索页面的宿主数据面（默认关键词 moss 钩 / stardust extra 置空 /
        // 热搜+发现 square 解析器 / 发现 guessRecommend 回调）。2026-11-06 补 —— site45 的
        // okhttp 改写对 7.4.0 的三条数据源一条都命中不了，取证与实现见 [SearchPurifyHost] 文件头。
        // ★ 主装载点已提前到 Module.onPackageLoaded（installEarly，修复首装竞态 +
        //   首次进搜索页残留词）；这里只是兜底重试 —— 早装成功时它直接返回，不会重复注册。
        site57SearchPurifyHost(xp, cl)
        // site47-54（AB 配置面 / blconfig 覆盖）**故意不在这里装**：它必须早于 DexKit 就绪。
        // 宿主主进程启动后 ~1.2s 就会读 blconfig 布尔值，而本循环要等 `DexWarmUp.awaitReady`
        // （实测 +3.2s）才轮到 adblock ⇒ 放这里等于错过全部启动期读取，覆盖表形同虚设。
        // 实际装载点：`Module.onHostReady` 里 DexKit 之前那一段（见 [AbConfigFeature.install]）。
        Logger.i("adblock", HookRegistry.report())
    }

    /**
     * site 41：屏蔽弹幕氛围反馈（`/x/v2/dm/qoe/show` → 固定 `show=false`）。
     * 实现在 [DmFeedbackFeature]（挂在 moss okhttp 汇聚点上重建响应体）。
     */
    private fun site41DmFeedback(xp: IHookBridge, cl: ClassLoader) {
        DmFeedbackFeature.install(xp, cl)
    }

    // site42「隐藏右上角热门活动图标」已删除（2026-12-13 清理，功能下线）。

    /** site43/44：按类型净化搜索结果（同步改返回值 + 异步代理 handler，见 [SearchPurifyFeature]）。 */
    private fun site43SearchPurify(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyFeature.install(xp, cl)
    }

    /** site45：净化搜索页面（okhttp 响应体 JSON 改写，见 [SearchPurifyPageFeature]）。 */
    private fun site45SearchPurifyPage(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyPageFeature.install(xp, cl)
    }

    /** site46：屏蔽番剧页面广告（okhttp 响应体 JSON 改写，见 [BangumiAdsFeature]）。 */
    private fun site46BangumiAds(xp: IHookBridge, cl: ClassLoader) {
        BangumiAdsFeature.install(xp, cl)
    }

    /** site57-61：净化搜索页面 · 宿主数据面（默认关键词/extra/热搜/发现，见 [SearchPurifyHost]）。 */
    private fun site57SearchPurifyHost(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyHost.install(xp, cl)
    }
}
