package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface

/**
 * 菜单项「屏蔽弹幕氛围反馈」（参考实现 `misc/…/patch/…` 的 `Settings.BlockDmFeedback` +
 * `patches/okhttp/hooks/DmQoeShow.kt`）的装钩层。
 *
 * 上游实现（16 行，逐字）：
 * ```
 * override fun shouldHook(url, status) = Settings.BlockDmFeedback() &&
 *     url.contains("/x/v2/dm/qoe/show") && status.isOk
 * override fun hook(...) = """{"code":0,"data":{"show":false,"info":null}}"""
 * ```
 * 即：**命中该接口且返回 200 时，直接把响应体换成固定 JSON**，弹幕氛围反馈就不会弹。
 *
 * LSPosed 侧挂在 [PlayerUniteFix.OKHTTP_INTERCEPTOR]（`com.bilibili.lib.moss.util.a#intercept`）
 * —— 这是本模块已有的 okhttp 汇聚点（[PlayerUniteFix] 用它标记 playViewUnite 通道），
 * `chain.proceed()` 拿到 `okhttp3.Response` 后按 [WatchLaterFix] 同款手法重建响应：
 * `newBuilder().body(ResponseBody.create(mediaType, FIXED)).removeHeader("Content-Length").build()`。
 *
 * 纪律：
 * - 只认 `encodedPath == "/x/v2/dm/qoe/show"` **且** `code == 200`，其余一律原样下发；
 * - 任何反射失败、body 取不到、builder 建不出 → 返回原响应（宁漏勿误杀）；
 * - 与 [PlayerUniteFix] 的同名方法钩**不同 id**（site 41），HookRegistry 不判重。
 */
internal object DmFeedbackFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE = 41

    private const val SIG = "adblock.dm_feedback(moss okhttp intercept)"

    /** 上游判据里的 URL 片段；运行期用 `encodedPath` 精确比对。 */
    internal const val TARGET_PATH = "/x/v2/dm/qoe/show"

    /** 上游给的固定响应体（逐字）。 */
    internal const val FIXED_BODY = """{"code":0,"data":{"show":false,"info":null}}"""

    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_DM_FEEDBACK)

    internal fun summary(): String =
        if (Prefs.bool(Prefs.K_ADBLOCK_DM_FEEDBACK)) {
            "屏蔽视频页弹幕氛围反馈弹窗（已开启）"
        } else {
            "屏蔽视频页弹幕氛围反馈弹窗"
        }

    /** 纯函数：只认这一个路径（抽出来便于单测）。 */
    internal fun isTarget(path: String?): Boolean = path == TARGET_PATH

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "master/roam feature off or 屏蔽弹幕氛围反馈关")
            return
        }
        // 9.20.0：旧 moss interceptor 包整体消失，改走 OkHttpWrapper#get() 共享汇聚点。
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        com.bilipnp.app.feature.compat.MossOkHttpBridge.add("adblock.dm_feedback") { result ->
            val replaced = runCatching { rewrite(result, bodyCls) }.getOrNull()
            if (replaced != null) {
                Logger.i("adblock", "dm_feedback: replaced body of $TARGET_PATH")
            }
            replaced
        }
        val armed = com.bilipnp.app.feature.compat.MossOkHttpBridge.install(xp, cl)
        register(
            true, armed,
            if (armed) {
                "armed on OkHttpWrapper#get -> $TARGET_PATH 固定返回 show=false"
            } else {
                "OkHttpWrapper#get not found on host"
            },
        )
    }

    /**
     * 命中则重建响应；否则返回 null（调用方下发原响应）。
     * 手法与 `WatchLaterFix.repairArg` 一致：peek 不消费原流 → 换 body → 去掉 Content-Length。
     */
    private fun rewrite(original: Any, responseBodyCls: Class<*>?): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        if (!isTarget(CompatReflect.callMethod(url, "encodedPath") as? String)) return null
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, FIXED_BODY)
            ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        val updated = CompatReflect.callMethod(builder, "build") ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        updated
    }.getOrNull()

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
