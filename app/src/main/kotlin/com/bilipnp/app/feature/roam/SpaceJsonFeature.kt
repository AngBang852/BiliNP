package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import io.github.libxposed.api.XposedInterface

/**
 * 「允许查看拉黑你的UP主空间」（site 105）的装钩层。
 *
 * 落在本模块既有的 okhttp 汇聚点 `com.bilibili.lib.moss.util.a#intercept`
 * （见 [OkHttpJsonRewrite]），与 [VideoJsonFeature]（site 100/101）、
 * `feature\adblock\BangumiAdsFeature`（site 46）同一宿主方法、**不同 id**。
 */
internal object SpaceJsonFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 短状态行（`HookRegistry.report()` 超 8192 字符会被 Logger 脱敏，见批次13 教训）。 */
    private val statuses = linkedMapOf<Int, String>()

    internal fun ignoreBlacklistOn(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST)

    /**
     * 只要「忽略拉黑」**或**「本地空间头图」**或**「长按自由复制」任一需要，
     * 就要装钩。
     *
     * ★ 2026-11-13 用户：「空间头图应用不生效」。
     *   原来 `on = ignoreBlacklistOn()` —— 用户没开那个拉黑开关时，`rewrite` 根本不会被执行，
     *   `SpaceCoverOverride` 写得再对也永远没机会换图。
     *
     * ★ 2026-12-04：「长按自由复制」也需要这条通道 —— 用户空间页是纯 Compose，
     *   长按取不到文本（见 [SpaceIdentity] 的 KDoc），只能从响应里缓存昵称/签名。
     */
    internal fun needSpaceRewrite(): Boolean =
        ignoreBlacklistOn() || SpaceCoverOverride.enabled() || SpaceCleanPolicy.enabled() ||
            CopyGuardFeature.enabledForSpace() || FestivalThemePolicy.enabled() ||
            // ★ 2026-12-07：装扮名称/编号两个开关也需要这条通道
            //   （关掉头图但只想改名称编号时，钩子也必须装上）。
            com.bilipnp.app.core.config.Prefs.bool(SpaceCoverImageHook.K_NAME_OFF) ||
            com.bilipnp.app.core.config.Prefs.bool(SpaceCoverImageHook.K_NAME_CUSTOM) ||
            // ★ 2026-12-07：头像挂件在空间页也要生效（用户：「空间页、动态、评论区
            //   都还是原来的」），这条通道必须为它挂上。
            PendantFeature.enabled()

    /**
     * 安装幂等守卫（2026-12-13 真机 DUPLICATE 修复）。
     *
     * 这条钩子会被调 **两次**：`Module.onModuleLoaded` 的早装（`forceOn = true`，此刻 Prefs 还没 init）
     * 与 `onHostReady` / `RoamFeature.install` 的常规装。第二次 `HookRegistry.register` 同 id
     * ⇒ 日志里 `DUPLICATE hook id=roam.105`，后一次登记被丢弃。
     *
     * 用 CAS 保证「只装第一次」：早装的 `forceOn=true` 语义更强（UI 之前挂上、开关逐次现查），
     * 所以让它先占位；后续调用直接返回，不再重复 register。
     */
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader, forceOn: Boolean = false) {
        if (!installed.compareAndSet(false, true)) return
        statuses.clear()
        // ★★ 2026-12-07：entry-only 宿主（9.21）的早装发生在 `onPackageLoaded`，
        //   此刻 Prefs 还没 init ⇒ `needSpaceRewrite()` 恒 false ⇒ 钩子不装，
        //   空间 JSON 从不改写（连带「官方挂件 URL」也记不到）。
        //   `forceOn=true` 时**无条件挂上**，各分支在 rewrite 里逐次现查开关。
        var outcome = OkHttpJsonRewrite.arm(
            xp = xp,
            cl = cl,
            feature = F,
            site = SpaceJsonPolicy.SITE,
            sig = SpaceJsonPolicy.SIG,
            on = forceOn || needSpaceRewrite(),
            path = SpaceJsonPolicy.PATH_SPACE,
            tag = "space json",
            isTarget = SpaceJsonPolicy::isSpace,
            rewrite = ::rewriteWithSponsorLabels,
        )
        // 9.20+：旧的 moss okhttp interceptor 类已消失，改挂 RuntimeHelper#getOkhttpWrapper 的
        // MossOkHttpBridge；这里只在旧路径没装上时补，避免同一响应被改写两次。
        if (!outcome.armed && (forceOn || needSpaceRewrite())) {
            val bridge = runCatching { MossOkHttpBridge.install(xp, cl) }.getOrDefault(false)
            if (bridge) {
                MossOkHttpBridge.add("space_json") { response ->
                    OkHttpJsonRewrite.rewriteResponse(
                        response, cl, SpaceJsonPolicy::isSpace, ::rewriteWithSponsorLabels, "space json",
                    )
                }
                outcome = OkHttpJsonRewrite.Outcome(
                    resolved = true,
                    armed = true,
                    reason = "armed on moss RuntimeHelper#getOkhttpWrapper -> ${SpaceJsonPolicy.PATH_SPACE}",
                )
            }
        }
        register(SpaceJsonPolicy.SIG, outcome.resolved, outcome.armed, outcome.reason)
        Logger.i(
            "roam",
            "space_json batch17: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site${SpaceJsonPolicy.SITE} ${SpaceJsonPolicy.PATH_SPACE} hidden_attribute]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun rewriteWithSponsorLabels(text: String?): String? {
        com.bilipnp.app.feature.sponsor.SponsorFeature.observe921SpaceJson(text)
        // 2026-12-04：顺手缓存空间页昵称/签名，供「长按自由复制」在纯 Compose 空间页使用。
        // 只读，不改响应；字段解析见 [SpaceIdentity]。
        SpaceIdentity.observe(text)
        // 2026-12-07：顺手判定「这是不是自己的空间」——空间头图只替换自己的空间。
        runCatching { SpaceHeaderWebHook.observeSpaceJson(text) }
        return SpaceJsonPolicy.rewrite(text)
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, SpaceJsonPolicy.SITE, sig, resolved, armed, reason)
        statuses[SpaceJsonPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
