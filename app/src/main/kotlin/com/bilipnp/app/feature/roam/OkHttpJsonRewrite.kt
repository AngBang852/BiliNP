package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface

/**
 * 本模块所有「okhttp 响应体 JSON 改写」项的公共机件（批次16 抽出，批次17 起共用）。
 *
 * 宿主汇聚点：[PlayerUniteFix.OKHTTP_INTERCEPTOR]（`com.bilibili.lib.moss.util.a#intercept`）。
 * 同一宿主方法上可以挂多条 hook，`HookRegistry.makeId(feature, site, sig)` 里带 site 与 sig，
 * 各条互不撞车（libxposed 允许同一方法多条 hook；见 `HookRegistry` KDoc）。
 *
 * 顺序纪律（不许违反）：
 * 1. 先判 `encodedPath`，不需要动就返回 null（**一眼不看 body**）；
 * 2. 只有确实命中才 `body.string()`（会消费原流）；
 * 3. 消费过必定重建响应 + `close()` 原 body。
 *
 * 与上游的刻意差异：上游用整条 URL 的 `contains`，本模块统一用 `encodedPath` 的 `contains`
 * （路径级子串，query 里的同名字符串不会误伤）。
 */
internal object OkHttpJsonRewrite {

    /** `PlayerUniteFix.OKHTTP_INTERCEPTOR` 所在宿主方法的协议类型名。 */
    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    /** 请求体类（[armRequestBody] 用）。 */
    private const val OKHTTP_REQUEST_BODY = "okhttp3.RequestBody"

    /** 只判开关就返回时，HookRegistry 里记的理由。 */
    internal const val GATE_OFF = "开关关闭或总闸关闭（未装钩）"

    /** 一次装钩的结果（由调用方映射成状态行里的 ARMED / MISSED / DUP）。 */
    internal data class Outcome(val resolved: Boolean, val armed: Boolean, val reason: String)

    /**
     * 钩 [PlayerUniteFix.OKHTTP_INTERCEPTOR]#intercept，命中 [isTarget] 的路径时用 [rewrite] 改写响应体。
     *
     * @param path 仅用于日志与状态行，描述本项覆盖哪些路径。
     * @param tag 日志前缀（如 `video json` / `space json`）。
     */
    internal fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        feature: String,
        site: Int,
        sig: String,
        on: Boolean,
        path: String,
        tag: String,
        isTarget: (String?) -> Boolean,
        rewrite: (String?) -> String?,
    ): Outcome {
        if (!on) return Outcome(false, false, GATE_OFF)

        val interceptor = runCatching {
            Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
        }.getOrNull()
        if (interceptor == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR} not found on host")
        }
        val method = CompatReflect.findMethod(interceptor, "intercept", 1)
        if (method == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept not resolvable")
        }
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()

        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(feature, site, sig))
                .intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val replaced = runCatching { doRewrite(result, bodyCls, isTarget, rewrite, tag) }.getOrNull()
                    replaced ?: result
                }
        }.exceptionOrNull()

        val armed = failure == null
        return Outcome(
            true,
            armed,
            if (armed) {
                "armed on ${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept -> $path"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** 命中则**重建**响应；不需要动则返回 null（调用方下发原响应，body 未被碰过）。 */
    private fun doRewrite(
        original: Any,
        responseBodyCls: Class<*>?,
        isTarget: (String?) -> Boolean,
        rewrite: (String?) -> String?,
        tag: String,
    ): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        val path = CompatReflect.callMethod(url, "encodedPath") as? String
        if (!isTarget(path)) return null
        Logger.i("roam", "$tag: hit " + (path ?: "-"))
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val read = readBody(body) ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        val newText = rewrite(read.text) ?: read.text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText)
            ?: read.bytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("roam", "$tag: rewritten $path")
        rebuilt
    }.getOrNull()

    /** 供 9.20+ `MossOkHttpBridge` 复用：传入 okhttp Response，命中路径则重建 body。 */
    internal fun rewriteResponse(
        original: Any,
        cl: ClassLoader,
        isTarget: (String?) -> Boolean,
        rewrite: (String?) -> String?,
        tag: String,
    ): Any? {
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        return doRewrite(original, bodyCls, isTarget, rewrite, tag)
    }

    /** 供 9.20+ `MossOkHttpBridge` 复用：按完整 URL 判定后重建响应。 */
    internal fun rewriteResponseWithUrl(
        original: Any,
        cl: ClassLoader,
        isTargetUrl: (String?) -> Boolean,
        rewrite: (String?, String?) -> String?,
        tag: String,
    ): Any? {
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url")?.toString() ?: return null
        if (!isTargetUrl(url)) return null
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        return doTransformRewrite(original, bodyCls, url, rewrite, tag)
    }

    /**
     * 一次 body 读取的结果：文本 + **原始字节**。
     *
     * ★ 2026-12-04：`body.string()` 会消费原流，而 `rebuild()` 万一失败，
     * 调用方只能下发一份空 body（页面空白 / JSON 解析失败）。留字节是为了
     * 重建失败时用 `ResponseBody.create(MediaType, byte[])` 再兜一次。
     */
    private class BodyRead(val text: String, val bytes: ByteArray?)

    private fun readBody(body: Any): BodyRead? {
        val bytes = CompatReflect.callMethod(body, "bytes") as? ByteArray
        val text = bytes?.toString(Charsets.UTF_8)
            ?: (CompatReflect.callMethod(body, "string") as? String)
            ?: return null
        return BodyRead(text, bytes)
    }

    /**
     * `newBuilder().body(ResponseBody.create(mediaType, payload)).removeHeader("Content-Length").build()`。
     *
     * @param payload `String`（正常路径）或 `ByteArray`（重建失败后的兜底）——
     *   `CompatReflect.callStatic` 按 `isInstance` 匹配重载，两种类型会命中不同的 `create`。
     */
    private fun rebuild(original: Any, bodyClass: Class<*>, mediaType: Any?, payload: Any): Any? {
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, payload) ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        // body.string() 已解压；保留 Content-Encoding: gzip 会让宿主对明文再解压一次。
        CompatReflect.callMethod(builder, "removeHeader", "Content-Encoding")
        return CompatReflect.callMethod(builder, "build")
    }

    /**
     * 「只看不改」变体：命中 [isTarget] 时把 `(request, text)` 交给 [observe]，**响应内容一字不改**。
     *
     * 因为 `body.string()` 已经消费原流，返回给宿主的仍是重建出来的同文本响应 —— 语义等价，
     * 但长度头会被去掉（与 [arm] 的改写路径同一纪律）。
     */
    internal fun armObserve(
        xp: XposedInterface,
        cl: ClassLoader,
        feature: String,
        site: Int,
        sig: String,
        on: Boolean,
        path: String,
        tag: String,
        isTarget: (String?) -> Boolean,
        observe: (Any?, String?) -> Unit,
    ): Outcome {
        if (!on) return Outcome(false, false, GATE_OFF)

        val interceptor = runCatching {
            Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
        }.getOrNull()
        if (interceptor == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR} not found on host")
        }
        val method = CompatReflect.findMethod(interceptor, "intercept", 1)
        if (method == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept not resolvable")
        }
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()

        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(feature, site, sig))
                .intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val replaced = runCatching {
                        doObserve(result, bodyCls, isTarget, observe, tag)
                    }.getOrNull()
                    replaced ?: result
                }
        }.exceptionOrNull()

        val armed = failure == null
        return Outcome(
            true,
            armed,
            if (armed) {
                "armed on ${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept -> $path"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /**
     * 「请求侧改写 + 响应侧改写」双面变体（批次21 为直播默认原画抽出）。
     *
     * 与 [arm] 的区别：本变体先看**请求 URL**，[transformUrl] 返回非空时用
     * `request.newBuilder().url(...).build()` 重建请求并自己调 `proceed(新请求)`（相当于替宿主发请求）；
     * 响应回来后，只有 URL 命中 [isTargetUrl] 才把 `(url, text)` 交给 [rewrite]。
     *
     * 纪律：`transformUrl` 抛异常或返回 null ⇒ 原样 `chain.proceed()`，绝不让整条请求失败。
     */
    internal fun armTransform(
        xp: XposedInterface,
        cl: ClassLoader,
        feature: String,
        site: Int,
        sig: String,
        on: Boolean,
        path: String,
        tag: String,
        isTargetUrl: (String?) -> Boolean,
        transformUrl: (String) -> String?,
        rewrite: (String?, String?) -> String?,
    ): Outcome {
        if (!on) return Outcome(false, false, GATE_OFF)

        val interceptor = runCatching {
            Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
        }.getOrNull()
        if (interceptor == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR} not found on host")
        }
        val method = CompatReflect.findMethod(interceptor, "intercept", 1)
        if (method == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept not resolvable")
        }
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()

        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(feature, site, sig))
                .intercept { chain ->
                    val interceptChain = chain.args.getOrNull(0)
                    val originalUrl = interceptChain?.let { c ->
                        CompatReflect.callMethod(c, "request")?.let { r ->
                            CompatReflect.callMethod(r, "url")?.toString()
                        }
                    }
                    val target = originalUrl != null && isTargetUrl(originalUrl)
                    val newUrl = if (target && originalUrl != null) {
                        runCatching { transformUrl(originalUrl) }.getOrNull()
                    } else {
                        null
                    }
                    val response = if (newUrl != null && interceptChain != null) {
                        val rebuiltRequest = runCatching {
                            val request = CompatReflect.callMethod(interceptChain, "request")
                            val builder = request?.let { CompatReflect.callMethod(it, "newBuilder") }
                            if (builder != null) {
                                CompatReflect.callMethod(builder, "url", newUrl)
                                CompatReflect.callMethod(builder, "build")
                            } else {
                                null
                            }
                        }.getOrNull()
                        val throughNew = rebuiltRequest?.let {
                            runCatching { CompatReflect.callMethod(interceptChain, "proceed", it) }.getOrNull()
                        }
                        if (throughNew != null) {
                            Logger.i("roam", "$tag: request rewritten -> $newUrl")
                            throughNew
                        } else {
                            chain.proceed()
                        }
                    } else {
                        chain.proceed()
                    }
                    if (response == null || !target) return@intercept response
                    val replaced = runCatching {
                        doTransformRewrite(response, bodyCls, newUrl ?: originalUrl, rewrite, tag)
                    }.getOrNull()
                    replaced ?: response
                }
        }.exceptionOrNull()

        val armed = failure == null
        return Outcome(
            true,
            armed,
            if (armed) {
                "armed on ${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept -> $path"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** 响应侧：命中则把 `(url, text)` 交给 [rewrite]，返回非空就重建响应。 */
    private fun doTransformRewrite(
        original: Any,
        responseBodyCls: Class<*>?,
        url: String?,
        rewrite: (String?, String?) -> String?,
        tag: String,
    ): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val read = readBody(body) ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        val newText = rewrite(url, read.text) ?: read.text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText)
            ?: read.bytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("roam", "$tag: rewritten ${LiveRoomQnPolicy.pathOf(url ?: "")}")
        rebuilt
    }.getOrNull()

    /** 命中则读文本交给 [observe] 后**按原文本重建**；不需要动则返回 null（原响应与 body 都没被碰）。 */
    private fun doObserve(
        original: Any,
        responseBodyCls: Class<*>?,
        isTarget: (String?) -> Boolean,
        observe: (Any?, String?) -> Unit,
        tag: String,
    ): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        val path = CompatReflect.callMethod(url, "encodedPath") as? String
        if (!isTarget(path)) return null
        Logger.i("roam", "$tag: hit " + (path ?: "-"))
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val read = readBody(body) ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        runCatching { observe(request, read.text) }
        val rebuilt = rebuild(original, bodyClass, mediaType, read.text)
            ?: read.bytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("roam", "$tag: observed $path")
        rebuilt
    }.getOrNull()

    /**
     * 「请求体改写」变体（批次28 为「禁止自动订阅合集」抽出）。
     *
     * 命中 [isTargetUrl] 时把 `(url, 请求体文本)` 交给 [rewrite]，返回非空就用
     * `request.newBuilder().method(原 method, 新 RequestBody)` 重建请求再 `proceed`；
     * 返回 null / 抛异常 ⇒ 原样 `chain.proceed()`。
     *
     * 为什么必须重建 RequestBody：宿主发的是 `application/x-www-form-urlencoded`，
     * okhttp 的 body 不可变，只能造一个新的再挂回 builder。
     */
    internal fun armRequestBody(
        xp: XposedInterface,
        cl: ClassLoader,
        feature: String,
        site: Int,
        sig: String,
        on: Boolean,
        path: String,
        tag: String,
        isTargetUrl: (String?) -> Boolean,
        rewrite: (String?, String?) -> String?,
    ): Outcome {
        if (!on) return Outcome(false, false, GATE_OFF)

        val interceptor = runCatching {
            Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
        }.getOrNull()
        if (interceptor == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR} not found on host")
        }
        val method = CompatReflect.findMethod(interceptor, "intercept", 1)
        if (method == null) {
            return Outcome(false, false, "${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept not resolvable")
        }
        val okioBuffer = runCatching { Class.forName("okio.Buffer", false, cl) }.getOrNull()
        val requestBodyCls = runCatching { Class.forName(OKHTTP_REQUEST_BODY, false, cl) }.getOrNull()

        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(feature, site, sig))
                .intercept { chain ->
                    val interceptChain = chain.args.getOrNull(0) ?: return@intercept chain.proceed()
                    val request = CompatReflect.callMethod(interceptChain, "request")
                    val url = request?.let { CompatReflect.callMethod(it, "url") }
                    val urlText = url?.toString()
                    if (urlText == null || !isTargetUrl(urlText)) return@intercept chain.proceed()
                    val newBody = runCatching {
                        val body = CompatReflect.callMethod(request!!, "body")
                        val text = bodyText(body, okioBuffer) ?: return@runCatching null
                        val newText = rewrite(urlText, text) ?: return@runCatching null
                        val mediaType = CompatReflect.callMethod(body!!, "contentType")
                        val rebuiltBody = requestBody(requestBodyCls, mediaType, newText) ?: return@runCatching null
                        val builder = CompatReflect.callMethod(request, "newBuilder")
                        val methodName = CompatReflect.callMethod(request, "method") as? String
                        if (builder == null || methodName == null) return@runCatching null
                        CompatReflect.callMethod(builder, "method", methodName, rebuiltBody)
                        CompatReflect.callMethod(builder, "build")
                    }.getOrNull() ?: return@intercept chain.proceed()
                    val throughNew = runCatching {
                        CompatReflect.callMethod(interceptChain, "proceed", newBody)
                    }.getOrNull()
                    if (throughNew != null) {
                        Logger.i("roam", "$tag: request body rewritten ${LiveRoomQnPolicy.pathOf(urlText)}")
                        throughNew
                    } else {
                        chain.proceed()
                    }
                }
        }.exceptionOrNull()

        val armed = failure == null
        return Outcome(
            true,
            armed,
            if (armed) {
                "armed on ${PlayerUniteFix.OKHTTP_INTERCEPTOR}#intercept (request body) -> $path"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** 请求体文本：`body.writeTo(okio.Buffer())` 再 `readUtf8()`。 */
    private fun bodyText(body: Any?, bufferCls: Class<*>?): String? = runCatching {
        val cls = bufferCls ?: return null
        val buffer = cls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        if (!CompatReflect.invokeVoid(body ?: return null, "writeTo", buffer)) return null
        CompatReflect.callMethod(buffer, "readUtf8") as? String
    }.getOrNull()

    /** `okhttp3.RequestBody.create(MediaType, String)`：okhttp4 是 companion 上的 @JvmStatic，两种形态都试。 */
    private fun requestBody(cls: Class<*>?, mediaType: Any?, text: String): Any? = runCatching {
        val target = cls ?: return null
        val create = target.methods.firstOrNull { m ->
            m.name == "create" && m.parameterCount == 2 &&
                m.parameterTypes[1] == String::class.java &&
                (mediaType == null || m.parameterTypes[0].isInstance(mediaType))
        }
        if (create != null) {
            create.isAccessible = true
            return@runCatching create.invoke(null, mediaType, text)
        }
        val companion = target.getField("Companion").get(null) ?: return null
        val viaCompanion = companion.javaClass.methods.firstOrNull { m ->
            m.name == "create" && m.parameterCount == 2 && m.parameterTypes[1] == String::class.java
        } ?: return null
        viaCompanion.isAccessible = true
        viaCompanion.invoke(companion, mediaType, text)
    }.getOrNull()
}
