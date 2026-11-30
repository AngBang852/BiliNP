package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import io.github.libxposed.api.XposedInterface

/**
 * 「修复UP主空间」（site 112）的装钩层。
 *
 * 与 [SpaceJsonFeature]（site 105，去 `data.hidden_attribute`）同一宿主汇聚点
 * `com.bilibili.lib.moss.util.a#intercept`，但职责不同：
 * - site 105 是「响应还能用，只删一个字段」→ 走 [OkHttpJsonRewrite.arm]；
 * - site 112 是「响应已经坏了（`code != 0`），整条换成用账号卡重建的空间」→ 走
 *   [OkHttpJsonRewrite.armTransform]，因为重建需要请求 URL 里的 `vmid`，
 *   而 `arm` 的 `rewrite` 只拿得到响应文本。
 *
 * 取卡片用 [HttpText.getText]（`HttpURLConnection`，5s/8s 超时，失败返 null 不抛）；
 * 本钩子跑在 okhttp 的工作线程上，同步取一次卡片不会卡主线程 —— 与上游 `BiliRoamingApi.getSpace`
 * 在同一 hook 里同步 `HttpClient.get` 的行为一致。
 */
internal object SpaceFixFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val TAG = "space fix"

    /** 短状态行（`HookRegistry.report()` 超 8192 字符会被 Logger 脱敏，见批次13 教训）。 */
    private val statuses = linkedMapOf<Int, String>()

    /** 重建失败的原因（只在日志里看，不进 HookRegistry 理由行）。 */
    @Volatile
    private var fixNote: String = ""

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(SpaceFixPolicy.KEY)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        fixNote = ""
        var outcome = OkHttpJsonRewrite.armTransform(
            xp = xp,
            cl = cl,
            feature = F,
            site = SpaceFixPolicy.SITE,
            sig = SpaceFixPolicy.SIG,
            on = enabled(),
            path = SpaceFixPolicy.PATH_SPACE,
            tag = TAG,
            isTargetUrl = { url -> url != null && SpaceFixPolicy.isSpace(LiveRoomQnPolicy.pathOf(url)) },
            transformUrl = { null },
            rewrite = { url, text -> rebuildFromHost(url, text) },
        )
        // 9.20+：旧 interceptor 类消失，补挂 RuntimeHelper#getOkhttpWrapper 的桥。
        if (!outcome.armed && enabled()) {
            val bridge = runCatching { MossOkHttpBridge.install(xp, cl) }.getOrDefault(false)
            if (bridge) {
                MossOkHttpBridge.add("space_fix") { response ->
                    OkHttpJsonRewrite.rewriteResponseWithUrl(
                        response, cl,
                        { url -> url != null && SpaceFixPolicy.isSpace(LiveRoomQnPolicy.pathOf(url)) },
                        { url, text -> rebuildFromHost(url, text) },
                        TAG,
                    )
                }
                outcome = OkHttpJsonRewrite.Outcome(
                    resolved = true,
                    armed = true,
                    reason = "armed on moss RuntimeHelper#getOkhttpWrapper -> ${SpaceFixPolicy.PATH_SPACE}",
                )
            }
        }
        register(SpaceFixPolicy.SIG, outcome.resolved, outcome.armed, outcome.reason)
        Logger.i(
            "roam",
            "space_fix batch22: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site${SpaceFixPolicy.SITE} ${SpaceFixPolicy.PATH_SPACE} rebuild from getCardByMid]" +
                if (fixNote.isEmpty()) "" else "  note=$fixNote",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /**
     * 只在「确实坏了」时重建：`code != 0` 且能从 URL 里取到 `vmid`。
     *
     * 取不到 `vmid` / 卡片接口异常 / 卡片缺字段 ⇒ 返回 null，宿主原响应原样下发（上游同此行为）。
     */
    internal fun rebuildFromHost(url: String?, text: String?): String? {
        if (!SpaceFixPolicy.shouldFix(text)) return null
        val mid = SpaceFixPolicy.vmidOf(LiveRoomQnPolicy.queryOf(url ?: ""))
        if (mid == null) {
            fixNote = "vmid missing"
            return null
        }
        val cardText = HttpText.getText(SpaceFixPolicy.cardUrl(mid))
        if (cardText == null) {
            fixNote = "card fetch failed mid=$mid"
            Logger.w("roam", "$TAG: card fetch failed mid=$mid")
            return null
        }
        val rebuilt = SpaceFixPolicy.rebuild(cardText, mid)
        if (rebuilt == null) {
            fixNote = "card unusable mid=$mid"
            Logger.w("roam", "$TAG: card unusable mid=$mid")
            return null
        }
        Logger.i("roam", "$TAG: rebuilt space for mid=$mid")
        return rebuilt
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, SpaceFixPolicy.SITE, sig, resolved, armed, reason)
        statuses[SpaceFixPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
