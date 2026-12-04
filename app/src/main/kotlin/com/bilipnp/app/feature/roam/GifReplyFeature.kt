package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 菜单项「允许非会员用户上传GIF动图」（上游 `Settings.UnlockGif`，键 `unlock_gif`）的纯逻辑。
 *
 * 上游实现在 **okhttp 侧两个文件**（`_scratch_brx\brx_src\integrations\app\src\main\java\
 * app\revanced\bilibili\patches\okhttp\hooks\`）：
 * | 文件 | 判据 | 行为 |
 * |---|---|---|
 * | `VipPrivilegeInfo.kt` | `/x/vip/vip_privilege/info` **且** query 含 `privilege_key=vip_pick_up_animated_image_in_reply` | `data.allow = true`、`data.is_vip = true` |
 * | `ReplyAdd.kt` | `/x/v2/reply/add`，且 `data.success_action == 0` | `content.picture_scale = 1.5`；每个 `pictures[i]` 去掉 `top_right_icon`、置 `play_gif_thumbnail = true` |
 *
 * ★ 三条要点：
 * 1. `VipPrivilegeInfo` 的判据**同时含路径与 query 参数** ⇒ 运行期除 `encodedPath` 还必须读
 *    `encodedQuery`（本模块与上游唯一不同处：上游对整条 URL 做 `contains`）。
 * 2. `ReplyAdd` 上游还会调 `CommentChecker.checkComment(...)`，那属于**另一个**设置项
 *    （「报告评论审查结果」`check_comment`），本对象刻意不做。
 * 3. 两个端点**都**归 `unlock_gif` 一个开关管（上游同一个 `Settings.UnlockGif()`）。
 *
 * 本对象只做纯计算与 JSON 改写，便于单测（见 `GifReplyPageTest`）。
 */
internal object GifReplyPage {

    internal const val PATH_VIP_PRIVILEGE = "/x/vip/vip_privilege/info"

    internal const val PATH_REPLY_ADD = "/x/v2/reply/add"

    internal const val PRIVILEGE_KEY = "privilege_key=vip_pick_up_animated_image_in_reply"

    /** 上游逐字：`content.put("picture_scale", 1.5)`。 */
    internal const val PICTURE_SCALE = 1.5

    /** 用于「路径形近但没命中」诊断的宽松片段（不含 query）。 */
    internal const val NEAR_VIP_PRIVILEGE = "/x/vip/vip_privilege"

    internal enum class Action { NONE, VIP_PRIVILEGE, REPLY_ADD }

    internal fun actionFor(path: String?, query: String?): Action = when {
        path == PATH_VIP_PRIVILEGE && query != null && query.contains(PRIVILEGE_KEY) ->
            Action.VIP_PRIVILEGE

        path == PATH_REPLY_ADD -> Action.REPLY_ADD

        else -> Action.NONE
    }

    /** 路径看起来像目标但 `actionFor` 没命中 —— 只用于打一行诊断日志。 */
    internal fun isNearMiss(path: String?): Boolean =
        path != null && (path.contains(NEAR_VIP_PRIVILEGE) || path.contains(PATH_REPLY_ADD))

    /**
     * `data.allow = true` / `data.is_vip = true`；没有 `data` 对象则返回 null（不动）。
     *
     * 上游是「无论如何都 `.toString()` 回去」，本对象按本模块约定（返回 null = 不下发新体）
     * 收窄：**只有真的能改到 `data` 时才重建**，否则放行原响应。
     */
    internal fun rewriteVipPrivilege(body: String?): String? = runCatching {
        val json = JSONObject(body ?: return null)
        val data = json.optJSONObject("data") ?: return null
        data.put("allow", true)
        data.put("is_vip", true)
        json.toString()
    }.getOrNull()

    /**
     * `/x/v2/reply/add` 的 GIF 解锁字段；条件不满足返回 null（不动）。
     *
     * 与上游逐条对齐：`success_action != 0` → 不动；`data.reply.content` 缺失 → 不动；
     * `pictures` 缺失或为空 → **仍**写 `picture_scale`（上游就是无条件写的）。
     */
    internal fun rewriteReplyAdd(body: String?): String? = runCatching {
        val json = JSONObject(body ?: return null)
        val data = json.optJSONObject("data") ?: return null
        if (data.optInt("success_action", -1) != 0) return null
        val reply = data.optJSONObject("reply") ?: return null
        val content = reply.optJSONObject("content") ?: return null
        content.put("picture_scale", PICTURE_SCALE)
        content.optJSONArray("pictures")?.let { pictures ->
            for (i in 0 until pictures.length()) {
                val picture = pictures.optJSONObject(i) ?: continue
                picture.remove("top_right_icon")
                picture.put("play_gif_thumbnail", true)
            }
        }
        json.toString()
    }.getOrNull()
}

/**
 * 装钩层：挂在 [PlayerUniteFix.OKHTTP_INTERCEPTOR]（`com.bilibili.lib.moss.util.a#intercept`），
 * 与 [DmFeedbackFeature] / [SearchPurifyPageFeature] / [BangumiAdsFeature] 同一个汇聚点、
 * **不同 id**（site 94），HookRegistry 不判重。
 *
 * 「形近路径」诊断：本功能两个端点的判据是**精确路径**（有意收窄，避免误伤同形路径）。
 * 代价是如果宿主真实路径与我们写死的常量差一个字符，功能会**静默不生效**。
 * 为了在设备上一条日志就能定位这种情况，这里对「路径像目标但没命中」打**最多 3 行**日志。
 */
internal object GifReplyFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val SITE = 94

    private const val SIG = "roam.unlock_gif(moss okhttp intercept json rewrite)"

    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    private const val NEAR_MISS_LOG_LIMIT = 3

    private val nearMissCount = AtomicInteger(0)

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ROAM) &&
            Prefs.bool(Prefs.K_ROAM_UNLOCK_GIF)

    internal fun summary(): String = "解除评论 GIF 动图上传限制"

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "roam.unlock_gif=false 或总闸关闭（未装钩）")
            return
        }
        val interceptor = runCatching {
            Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
        }.getOrNull()
        if (interceptor == null) {
            register(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR} not found on host")
            return
        }
        val method = CompatReflect.findMethod(interceptor, "intercept", 1)
        if (method == null) {
            register(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept not resolvable")
            return
        }
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val replaced = runCatching { rewrite(result, bodyCls) }.getOrNull()
                    if (replaced == null) {
                        result
                    } else {
                        replaced
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            true, armed,
            if (armed) {
                "armed on ${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept -> " +
                    "${GifReplyPage.PATH_VIP_PRIVILEGE} / ${GifReplyPage.PATH_REPLY_ADD}"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /**
     * 命中则**重建**响应；不需要动则返回 null（调用方下发原响应，body 未被碰过）。
     */
    private fun rewrite(original: Any, responseBodyCls: Class<*>?): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        val path = CompatReflect.callMethod(url, "encodedPath") as? String
        val query = CompatReflect.callMethod(url, "encodedQuery") as? String
        val action = GifReplyPage.actionFor(path, query)
        if (action == GifReplyPage.Action.NONE) {
            if (GifReplyPage.isNearMiss(path) && nearMissCount.getAndIncrement() < NEAR_MISS_LOG_LIMIT) {
                Logger.i(
                    "roam",
                    "gif reply: near-miss path=$path query=${query?.take(80) ?: "<null>"}",
                )
            }
            return null
        }
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        // ★ 2026-12-04：留一份原始字节。`string()` 会消费原流，而 `rebuild()` 万一失败，
        //   直接 return null 会让调用方下发**已被抽干**的原响应（宿主拿到空 body，
        //   表现为「发 Gif 后没反应 / 解析失败」）。有字节就能再兜一次。
        val rawBytes = CompatReflect.callMethod(body, "bytes") as? ByteArray
        val text = rawBytes?.toString(Charsets.UTF_8)
            ?: (CompatReflect.callMethod(body, "string") as? String)
            ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        val newText = when (action) {
            GifReplyPage.Action.VIP_PRIVILEGE -> GifReplyPage.rewriteVipPrivilege(text)
            GifReplyPage.Action.REPLY_ADD -> GifReplyPage.rewriteReplyAdd(text)
            GifReplyPage.Action.NONE -> null
        } ?: text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText)
            ?: rawBytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("roam", "gif reply: rewrote body of $path")
        rebuilt
    }.getOrNull()

    /**
     * `newBuilder().body(ResponseBody.create(mediaType, payload)).removeHeader("Content-Length").build()`。
     *
     * ★ 2026-12-04：① 补 `removeHeader("Content-Encoding")` —— 本文件原来漏了这一条，
     *   而另外三处同型实现（`OkHttpJsonRewrite` / `BangumiAdsFeature` / `SearchPurifyPage`）
     *   都有；`string()`/`bytes()` 已解压，保留 gzip 头会让宿主对明文再解压一次。
     *   ② `payload` 收 `Any`：`String` 与 `ByteArray` 会命中不同的 `create` 重载。
     */
    private fun rebuild(original: Any, bodyClass: Class<*>, mediaType: Any?, payload: Any): Any? {
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, payload) ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        CompatReflect.callMethod(builder, "removeHeader", "Content-Encoding")
        return CompatReflect.callMethod(builder, "build")
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
