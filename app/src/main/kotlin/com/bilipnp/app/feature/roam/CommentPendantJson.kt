package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * **评论区头像挂件（okhttp JSON 层，2026-12-07 定案）**。
 *
 * ## 为什么必须在 JSON 层做
 *
 * 评论列表在 9.21 是 **Compose 渲染**，实测证据（真机）：
 * - `ViewGroup#addView` 探针里评论区只出现 `ComposeView` / `AndroidComposeView`；
 * - 三个原生头像钩子（`LayerAvatarView` / `PendantAvatarView` /
 *   `CommentWrapAvatarFrameLayout`）**全部零命中**；
 * - protobuf `MemberV2$Garb#getPendantImage`、`Member#getGarbPendantImage` **零命中**；
 * - 转换后的模型 `BiliComment#getPendant()` / `#getFace()` **零命中**。
 *
 * 结论：UI 不经过这些入口读数据 ⇒ 只能在**接口响应**里改，
 * 这与空间头图（`SpaceJsonPolicy`）用的是同一条通道。
 *
 * ## 改什么
 *
 * 评论列表接口（`/x/v2/reply*`、`/x/v2/reply/wbi/main`）的
 * `data.replies[].member` 里，自己的那条：
 * - `member.user_sailing.pendant.image` ← 配置的挂件 URL（没有 `user_sailing` 就造一个）
 *
 * 别人的评论一律不动（`member.mid` 与登录 mid 比对）。
 */
internal object CommentPendantJson {

    private const val TAG = "roam"
    private const val FEATURE = HookRegistry.FEATURE_ROAM
    private const val SITE = 176
    private const val SIG = "roam.comment_pendant(okhttp json rewrite)"

    /** 评论列表接口路径前缀。 */
    private val PATHS = arrayOf(
        "/x/v2/reply",
        "/x/v2/reply/wbi/main",
        "/x/v2/reply/reply",
        "/x/v2/reply/main",
        "/x/v2/feed/reply",
    )

    internal fun enabled(): Boolean =
        PendantFeature.enabled() && PendantFeature.pendantUrlOrNull() != null

    internal fun isTarget(path: String?): Boolean {
        if (path == null) return false
        // ★ 2026-12-07：把所有经过的 path 记下来（前 60 条），
        //   确认评论接口的真实路径到底长什么样（`Logger` 会脱敏，走文件）。
        if (pathProbe < 60) {
            pathProbe++
            runCatching {
                val d = Prefs.appContext?.getExternalFilesDir("probe") ?: return@runCatching
                java.io.File(d, "cpj_paths.txt").appendText(path + "\n")
            }
        }
        return PATHS.any { path == it || path.startsWith("$it?") || path.startsWith("$it/") }
    }

    /** 已记录 path 条数。 */
    @Volatile
    private var pathProbe = 0

    fun install(xp: XposedInterface, cl: ClassLoader) {
        // ★★ 2026-12-07：`Logger` 会去重/脱敏（多次出现「改了但日志里什么都没有」），
        //   这里直接**写文件**，确认 install() 到底有没有被调用。
        runCatching {
            val d = Prefs.appContext?.getExternalFilesDir("probe")
                ?: java.io.File("/sdcard/Android/data/tv.danmaku.bili/files/probe")
            d.mkdirs()
            java.io.File(d, "cpj_install.txt").appendText(
                "install called enabled=" + enabled() +
                    " pendantOn=" + PendantFeature.enabled() +
                    " urlLen=" + (PendantFeature.pendantUrlOrNull()?.length ?: -1) +
                    " self=" + SelfMid.get() + "\n",
            )
        }
        Logger.i(
            TAG,
            "comment_pendant: install() called enabled=" + enabled() +
                " pendantOn=" + PendantFeature.enabled() +
                " url=" + (PendantFeature.pendantUrlOrNull()?.length ?: -1),
        )
        // ★★ 2026-12-07 **关键**：这里**不能**用 `enabled()` 当闸门！
        //   entry-only 早装发生在 `onPackageLoaded`，此刻 Prefs **还没 init**，
        //   `enabled()` 恒 false ⇒ 钩子直接 return，之后再也不装（文件探针实证：
        //   `install called enabled=false pendantOn=false urlLen=-1 self=`）。
        //   与 `PendantFeature` / `SpaceHeaderWebHook` 一致：**先挂上，开关在
        //   rewrite 里逐次现查**。
        val wantOn = true
        var armed = false
        var reason = "hook() failed"
        val outcome = OkHttpJsonRewrite.arm(
            xp = xp,
            cl = cl,
            feature = FEATURE,
            site = SITE,
            sig = SIG,
            on = wantOn,
            path = "/x/v2/reply",
            tag = "comment pendant",
            isTarget = ::isTarget,
            rewrite = ::rewrite,
        )
        if (outcome.armed) {
            armed = true
            reason = outcome.reason
        } else {
            val bridge = runCatching { MossOkHttpBridge.install(xp, cl) }.getOrDefault(false)
            if (bridge) {
                MossOkHttpBridge.add("comment_pendant") { response ->
                    OkHttpJsonRewrite.rewriteResponse(
                        response, cl, ::isTarget, ::rewrite, "comment pendant",
                    )
                }
                armed = true
                reason = "armed on moss RuntimeHelper#getOkhttpWrapper -> /x/v2/reply"
            }
        }
        HookRegistry.register(FEATURE, SITE, SIG, true, armed, reason)
        Logger.i(TAG, "comment_pendant: armed=$armed $reason")
        // ★★ 2026-12-07 诊断：`MossOkHttpBridge` 的 handler 一次都没被调到
        //   （`isTarget` 零调用）⇒ 评论请求不走 moss 汇聚点。
        //   这里直接钩 **`okhttp3.OkHttpClient#newCall`**（所有 okhttp 请求的必经之路），
        //   把所有 path 记下来，找出评论接口的真实位置。
        installOkhttpPathProbe(xp, cl)
    }

    /**
     * 钩 `okhttp3.OkHttpClient#newCall(Request)`，记录所有请求 path。
     *
     * 为什么用这个：`MossOkHttpBridge` 只覆盖走 moss 汇聚点的 client；
     * 评论可能自己 `new OkHttpClient()`，那样 moss handler 收不到。
     * `newCall` 是 okhttp 的公共入口，任何 client 都会经过。
     */
    private fun installOkhttpPathProbe(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName("okhttp3.OkHttpClient", false, cl) }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "comment_pendant: okhttp3.OkHttpClient not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "newCall" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name == "okhttp3.Request"
            }?.also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "comment_pendant: newCall not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#newcall"))
                .intercept { chain ->
                    runCatching {
                        if (pathProbe < 400) {
                            pathProbe++
                            val req = chain.getArg(0)
                            val url = req?.javaClass?.getMethod("url")?.invoke(req)
                            val path = url?.javaClass?.getMethod("encodedPath")?.invoke(url) as? String
                            val d = Prefs.appContext?.getExternalFilesDir("probe")
                            if (d != null && path != null) {
                                java.io.File(d, "cpj_paths.txt").appendText(path + "\n")
                            }
                        }
                    }
                    chain.proceed()
                }
        }.isSuccess
        Logger.i(TAG, "comment_pendant: okhttp path probe armed=" + ok)
    }

    /**
     * 改响应体：把自己那条评论的 `member.user_sailing.pendant.image` 换成本地挂件。
     *
     * 只处理「自己」（`member.mid == selfMid`），别人一律不动。
     * 返回 null = 无需改动（调用方下发原文）。
     */
    internal fun rewrite(text: String?): String? = runCatching {
        // ★ 运行时闸门：早装时 Prefs 还没 init，这里逐次现查才准。
        val on = enabled()
        runCatching {
            val d = Prefs.appContext?.getExternalFilesDir("probe")
            if (d != null) {
                java.io.File(d, "cpj_call.txt").appendText(
                    "call on=$on self=" + SelfMid.get() +
                        " urlLen=" + (PendantFeature.pendantUrlOrNull()?.length ?: -1) +
                        " len=" + (text?.length ?: -1) + "\n",
                )
            }
        }
        if (!on) return null
        val self = SelfMid.get()
        if (self.isBlank()) return null
        val url = PendantFeature.pendantUrlOrNull() ?: return null
        val json = JSONObject(text ?: return null)
        val data = json.optJSONObject("data") ?: return null
        var changed = false

        // 主楼 + 楼中楼：replies / top_replies / root / reply_list …
        for (key in listOf("replies", "top_replies", "hots", "root", "reply_list")) {
            val arr = data.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (patchOne(item, self, url)) changed = true
                // 楼中楼
                for (k2 in listOf("replies")) {
                    val sub = item.optJSONArray(k2) ?: continue
                    for (j in 0 until sub.length()) {
                        val s = sub.optJSONObject(j) ?: continue
                        if (patchOne(s, self, url)) changed = true
                    }
                }
            }
        }
        // 详情接口：data.reply / data.root
        for (key in listOf("reply", "root")) {
            val one = data.optJSONObject(key) ?: continue
            if (patchOne(one, self, url)) changed = true
        }
        if (changed) {
            // ★ 2026-12-07：Logger 会去重/脱敏，命中证据落文件。
            runCatching {
                val d = Prefs.appContext?.getExternalFilesDir("probe") ?: return@runCatching
                java.io.File(d, "cpj_hit.txt").appendText("rewritten self=$self\n")
            }
            Logger.i(TAG, "comment_pendant: rewritten (self=$self)")
            json.toString()
        } else {
            runCatching {
                val d = Prefs.appContext?.getExternalFilesDir("probe") ?: return@runCatching
                java.io.File(d, "cpj_miss.txt").appendText("no self reply in this response\n")
            }
            null
        }
    }.getOrElse {
        runCatching {
            val d = Prefs.appContext?.getExternalFilesDir("probe")
            if (d != null) {
                java.io.File(d, "cpj_err.txt").appendText(
                    "rewrite err " + it.javaClass.simpleName + ": " + it.message + "\n",
                )
            }
        }
        null
    }

    /**
     * 改一条评论：`member.user_sailing.pendant.image`。
     *
     * `user_sailing` / `pendant` 可能不存在（用户没戴官方挂件时就是 null），
     * 需要**逐层创建**，否则 Compose 不会渲染挂件层。
     */
    private fun patchOne(item: JSONObject, self: String, url: String): Boolean {
        val member = item.optJSONObject("member") ?: item.optJSONObject("reply_control")?.let {
            item.optJSONObject("member")
        } ?: return false
        val mid = member.optString("mid").ifBlank { member.optLong("mid", 0L).toString() }
        if (mid != self) return false

        val sailing = member.optJSONObject("user_sailing") ?: JSONObject().also {
            member.put("user_sailing", it)
        }
        val pendant = sailing.optJSONObject("pendant") ?: JSONObject().also {
            sailing.put("pendant", it)
        }
        if (pendant.optString("image") == url) return false
        pendant.put("image", url)
        return true
    }
}
