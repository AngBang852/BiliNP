package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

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

    internal fun install(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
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
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, SIG))
            .intercept { chain ->
                val original = chain.args.getOrNull(0)
                if (original == null) return@intercept chain.proceed()
                com.bilipnp.app.feature.sponsor.SponsorFeature.observe921SpaceResponse(original)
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
                            { text -> SpaceIdentity.observe(text); SpaceJsonPolicy.rewrite(text) },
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
