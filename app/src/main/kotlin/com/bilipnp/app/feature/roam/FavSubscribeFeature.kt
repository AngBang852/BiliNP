package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「禁止自动订阅合集」（批次28，site 118）。
 *
 * 拦 `POST /x/v2/fav/video/add` 的请求体，把 `subscribe` 置 0（[FavSubscribePolicy.rewrite]）；
 * 走 [OkHttpJsonRewrite.armRequestBody] 的请求体重建通道（`request.newBuilder().method(...)`）。
 *
 * 半装说明见 [FavSubscribePolicy.versionNote]：只覆盖视频收藏这一条请求。
 */
internal object FavSubscribeFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "no_auto_subscribe"
    private const val GATE_OFF = "master/roam feature off"

    private val statuses = linkedMapOf<Int, String>()

    @Volatile
    private var note: String = ""

    @Volatile
    private var gate: Boolean = false

    @Volatile
    private var rewrittenCount: Int = 0

    fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(FavSubscribePolicy.KEY)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        gate = enabled()
        if (!gate) {
            register(resolved = true, armed = false, reason = if (!RoamFeature.enabled()) GATE_OFF else "开关关闭，未装钩")
            logLine()
            return
        }
        val outcome = OkHttpJsonRewrite.armRequestBody(
            xp = xp,
            cl = cl,
            feature = F,
            site = FavSubscribePolicy.SITE,
            sig = FavSubscribePolicy.SIG,
            on = true,
            path = FavSubscribePolicy.PATH_FAV_ADD,
            tag = TAG,
            isTargetUrl = { url -> FavSubscribePolicy.isFavAdd(LiveRoomQnPolicy.pathOf(url ?: "")) },
            rewrite = { _, body -> onBody(body) },
        )
        statuses[FavSubscribePolicy.SITE] = if (outcome.armed) "ARMED" else "MISSED"
        note = outcome.reason
        logLine()
    }

    private fun onBody(body: String?): String? = runCatching {
        if (!gate) return null
        val rewritten = FavSubscribePolicy.rewrite(body) ?: return null
        rewrittenCount++
        Logger.i("roam", "$TAG: subscribe stripped (#$rewrittenCount)")
        rewritten
    }.getOrNull()

    private fun logLine() {
        Logger.i(
            "roam",
            "no_auto_subscribe batch28: 118=${statuses[FavSubscribePolicy.SITE] ?: "MISSED"}" +
                "  [site118 /x/v2/fav/video/add subscribe -> 0] rewritten=$rewrittenCount",
        )
        if (note.isNotEmpty()) Logger.i("roam", "$TAG: $note")
        Logger.i("roam", HookRegistry.report())
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(
            F,
            FavSubscribePolicy.SITE,
            FavSubscribePolicy.SIG,
            resolved = resolved,
            armed = armed,
            reason = reason,
        )
        statuses[FavSubscribePolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
        note = reason
    }

    fun rewrittenCount(): Int = rewrittenCount
}
