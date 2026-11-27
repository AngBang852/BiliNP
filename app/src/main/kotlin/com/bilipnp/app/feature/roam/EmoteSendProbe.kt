package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **宿主发图链路的取证探针**（2026-11-12 用户：「表情面板点表情要能发出去」）。
 *
 * 要让本地表情「真的发出去」，必须照抄宿主自己的：
 * 1. 图片上传接口（multipart 字段名 / 返回结构）；
 * 2. 评论发图 `POST /x/v2/reply/add` 里 `pictures` 的元素结构；
 * 3. 私信发图 `send_msg` 的 `receiver_id` 等参数。
 *
 * 这三样猜不出来（猜错就是错误消息或风控）。这里挂 `armRequestBody`，
 * 把**宿主自己发图那一次**的 URL 与表单原样打到日志（截断 1200 字），
 * 据此再写发送代码。
 *
 * 只观察，不改写（`rewrite` 恒返回 null）。
 */
internal object EmoteSendProbe {

    private const val TAG = "roam"
    private const val F = "roam.emote_send_probe"
    private const val SITE = 147
    private const val SIG = "roam.emote_send_probe(request body)"

    /** 命中这些片段就记一条。 */
    private val KEYS = arrayOf(
        "upload", "reply/add", "send_msg", "msgfeed", "talker_id", "im/", "picture",
    )

    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val outcome = OkHttpJsonRewrite.armRequestBody(
            xp, cl,
            F, SITE, SIG,
            on = true,
            path = "upload | reply/add | send_msg",
            tag = TAG,
            isTargetUrl = { url ->
                url != null && KEYS.any { url.contains(it, ignoreCase = true) }
            },
            rewrite = { url, body ->
                runCatching { record(url, body) }
                null            // 永不改写
            },
        )
        HookRegistry.register(
            F, SITE, SIG,
            resolved = outcome.resolved,
            armed = outcome.armed,
            reason = outcome.reason,
        )
        Logger.i(TAG, "emote_send_probe: resolved=${outcome.resolved} armed=${outcome.armed} ${outcome.reason}")
    }

    private fun record(url: String?, body: String?) {
        val head = (url ?: return).substringBefore('?')
        val text = (body ?: "").replace("\n", " ").take(1200)
        val key = head + "|" + text.take(160)
        if (!seen.add(key)) return
        Logger.i(TAG, "send_probe url=$url")
        if (text.isNotBlank()) Logger.i(TAG, "send_probe body=$text")
    }
}