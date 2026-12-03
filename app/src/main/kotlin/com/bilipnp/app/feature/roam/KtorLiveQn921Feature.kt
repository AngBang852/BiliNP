package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「默认原画」的 ktor 兜底（2026-12-03）。
 *
 * 9.21 的直播 `getRoomPlayInfo` 走 ktor（`io.ktor.client.HttpClient`，classes25），
 * 不经 moss okhttp，也不经 `livebase.api.a#c`。宿主在 `LiveRoomApiHandler` 里把
 * **qn 硬编码成 0**（真机日志 `loadRoomPlayInfo-P0: ... qn = 0`），所以服务端按默认档下发。
 *
 * 这里 hook `HttpRequestBuilder#getUrl()`：返回的 `URLBuilder` 若指向
 * `getRoomPlayInfo` 且 qn 缺失/为 0，把 `urlString` 里的 qn 改成 10000。
 * ktor 的 URLBuilder 有 `urlString` 可变属性，改它比改 ParametersBuilder 稳。
 */
internal object KtorLiveQn921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 215
    private const val SIG = "roam.live_max_qn(ktor URLBuilder qn=10000)"
    private const val BUILDER = "io.ktor.client.request.HttpRequestBuilder"
    private const val TARGET_QN = 10000

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun on(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_LIVE_MAX_QN, false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(BUILDER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$BUILDER not found")
            return
        }
        val getUrl = runCatching { cls.getMethod("getUrl") }.getOrNull()
        if (getUrl == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "HttpRequestBuilder#getUrl not found")
            return
        }
        val armed = runCatching {
            xp.hook(getUrl)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val ub = chain.proceed()
                    if (on() && ub != null) runCatching { raise(ub) }
                    ub
                }
            true
        }.getOrElse {
            Logger.d("roam", "ktor_qn921 arm failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "ktor HttpRequestBuilder#getUrl qn forced to $TARGET_QN (toggle checked at intercept)"
            else "hook() rejected",
        )
        Logger.i("roam", "ktor_qn921 armed=$armed")
    }

    private fun raise(urlBuilder: Any) {
        val url = urlBuilder.toString()
        if (!url.contains("getRoomPlayInfo")) return
        if (url.contains("qn=$TARGET_QN")) return
        val newUrl = if (Regex("qn=\\d+").containsMatchIn(url)) {
            url.replace(Regex("qn=\\d+"), "qn=$TARGET_QN")
        } else {
            "$url${if (url.contains('?')) "&" else "?"}qn=$TARGET_QN"
        }
        val setter = urlBuilder.javaClass.methods.firstOrNull {
            it.name == "setUrlString" && it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: return
        setter.invoke(urlBuilder, newUrl)
        if (logged.compareAndSet(false, true)) {
            Logger.i("roam", "ktor qn raised -> ${newUrl.take(160)}")
        }
    }
}
