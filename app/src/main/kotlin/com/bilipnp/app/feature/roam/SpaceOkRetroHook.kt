package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
/**
 * 9.20+ 空间页的 **okretro 出口**：`BiliCall#a(okhttp3.Response)`。
 *
 * `MossOkHttpBridge` 只能覆盖走 moss `OkHttpWrapper` 的请求；9.21 用户空间页
 * （`SpaceApi.loadSpaceData`）走 okretro `BiliCall`，需要在响应转成 retrofit 之前改写。
 * 这里只按 URL 命中空间接口时改写，其它请求原样放行。
 */
internal object SpaceOkRetroHook {

    internal const val SITE = 174
    internal const val SIG = "roam.space(okretro BiliCall.a -> space rewrite)"

    private const val BILI_CALL = "com.bilibili.okretro.call.BiliCall"
    private const val OKHTTP_RESPONSE = "okhttp3.Response"

    /**
     * 安装幂等守卫（2026-12-13 真机 DUPLICATE 修复）。
     *
     * 本钩子被调 **三次**：`Module.onHostReady`（9.21 入口面补装）、`RoamFeature.install`
     * （9.20 完整模式）、`RoamFeature.installMiscOnly`（entryOnly 补装）。同一进程里后两者
     * 至少会跑一处，`HookRegistry.register` 撞同 id ⇒ `DUPLICATE hook id=roam.174`。
     *
     * 用 CAS 保证只装第一次；重复调用返回 true（= 已装好，调用方按成功处理）。
     */
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun install(xp: IHookBridge, cl: ClassLoader): Boolean {
        if (!installed.compareAndSet(false, true)) return true
        return installOnce(xp, cl)
    }

    private fun installOnce(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val callCls = Class.forName(BILI_CALL, false, cl)
        val responseCls = Class.forName(OKHTTP_RESPONSE, false, cl)
        val method = callCls.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterCount == 1 && it.parameterTypes[0] == responseCls
        } ?: run {
            HookRegistry.register(
                HookRegistry.FEATURE_ROAM, SITE, SIG, resolved = true, armed = false,
                reason = "BiliCall#a(okhttp3.Response) not found",
            )
            return false
        }
        method.isAccessible = true
        xp.hook(method)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, SIG))
            .intercept { chain ->
                val original = chain.args.getOrNull(0)
                if (original == null) return@intercept chain.proceed()
                com.bilipnp.app.feature.sponsor.SponsorFeature.observe921SpaceResponse(original)
                runCatching { com.bilipnp.app.feature.sponsor.SponsorHistory.observeResponse(original) }
                var out = original
                if (SpaceFixFeature.enabled()) {
                    val fixed = runCatching {
                        OkHttpJsonRewrite.rewriteResponseWithUrl(
                            out, cl,
                            { url -> url != null && SpaceFixPolicy.isSpace(LiveRoomQnPolicy.pathOf(url)) },
                            { url, text -> SpaceFixFeature.rebuildFromHost(url, text) },
                            "space fix",
                        )
                    }.getOrNull()
                    if (fixed != null) out = fixed
                }
                if (SpaceJsonFeature.needSpaceRewrite()) {
                    val rewritten = runCatching {
                        OkHttpJsonRewrite.rewriteResponse(
                            out, cl, SpaceJsonPolicy::isSpace,
                            // 2026-12-04：顺手缓存空间页昵称/签名（只读，不改响应），
                            // 供「长按自由复制」在纯 Compose 空间页使用（见 SpaceIdentity）。
                            // 2027-01-02：9.26 的空间页 /x/v2/space 走 okretro 这条路 —— 必须在这里
                            //   也判一次「是不是自己的空间」（写 SpaceHeaderResponse.ownSpace）。
                            //   原来只有 moss 路（SpaceJsonFeature.rewriteWithSponsorLabels）调了
                            //   observeSpaceJson，okretro 路没调 ⇒ ownSpace 永远是 false ⇒
                            //   H5 注入的 JS 对任何人的空间页都生效（头图被换成本地动图、挂件被换）。
                            { text ->
                                SpaceIdentity.observe(text)
                                runCatching { SpaceHeaderWebHook.observeSpaceJson(text) }
                                SpaceJsonPolicy.rewrite(text)
                            },
                            "space json",
                        )
                    }.getOrNull()
                    if (rewritten != null) out = rewritten
                }
                if (out === original) chain.proceed() else chain.proceed(arrayOf(out))
            }
        HookRegistry.register(
            HookRegistry.FEATURE_ROAM, SITE, SIG, resolved = true, armed = true,
            reason = "rewrite space response before okretro parses it",
        )
        Logger.i("roam", "space_okretro armed=true site=$SITE")
        true
    }.onFailure {
        Logger.w("roam", "space_okretro install failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrDefault(false)
}
