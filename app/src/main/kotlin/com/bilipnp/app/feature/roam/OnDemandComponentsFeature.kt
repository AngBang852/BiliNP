package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 按需下载组件库（2026-11-05，用户：「按需下载组件库加开关…做功能实现」）。
 *
 * ## 7.4.0 的实际接口（dex 实测，`_scratch/phone-bili-base-20261026.apk`）
 *
 * `com.bapis.bilibili.app.resource.v1.LegacyResourceMoss` 只有两个方法：
 * ```
 * download(DownloadReq)                     -> DownloadReply          // 同步
 * download(DownloadReq, MossResponseHandler) -> void                   // 异步
 * ```
 * 而 `DownloadReq` 只有 `type_`（String）和 `ver_`（String）两个字段 —— **没有列表**，
 * 所以上游那种「一次性批量请求所有组件」的钩子在这里**不存在**。
 * 换句话说 7.4.0 天然就是「一个一个要」，能做的「按需」只有一件事：
 * **同一组件在短时间内被重复索取时，直接回上次的结果，不再走一趟网络/IO。**
 *
 * ## 本实现
 *
 * - 只挂**同步**重载（异步那条要给 `MossResponseHandler` 回调，凭空造 reply 容易把调用方挂死）；
 * - 缓存键 = `type|ver`，TTL 10 分钟；命中直接返回上次的 `DownloadReply`；
 * - 只缓存**非空结果**，异常一律原样抛给调用方（宁可不缓存，不可掩错）。
 *
 * 日志：`on-demand component hit: type=... ver=...`，命中率可以在运行日志里直接看。
 */
internal object OnDemandComponentsFeature {

    private const val TAG = "roam.resource"
    private const val MOSS = "com.bapis.bilibili.app.resource.v1.LegacyResourceMoss"
    private const val TTL_MS = 10L * 60L * 1000L
    private const val MAX_ENTRIES = 64

    private class Entry(val reply: Any, val at: Long)

    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!Prefs.bool(Prefs.K_ROAM_ON_DEMAND_COMPONENTS)) {
            Logger.d(TAG, "on-demand components: toggle off")
            return
        }
        val moss = runCatching { cl.loadClass(MOSS) }.getOrNull()
        if (moss == null) {
            Logger.w(TAG, "on-demand components: $MOSS missing")
            return
        }
        // 同步重载：download(DownloadReq) -> DownloadReply
        val sync = runCatching {
            moss.getDeclaredMethod(
                "download",
                cl.loadClass("com.bapis.bilibili.app.resource.v1.DownloadReq"),
            )
        }.getOrNull()
        if (sync == null) {
            Logger.w(TAG, "on-demand components: sync download() not found")
            return
        }
        runCatching {
            xp.hook(sync)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("roam.resource.download")
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val key = keyOf(req)
                    val now = System.currentTimeMillis()
                    if (key != null) {
                        val hit = cache[key]
                        if (hit != null && now - hit.at <= TTL_MS) {
                            Logger.i(TAG, "on-demand component hit: $key")
                            return@intercept hit.reply
                        }
                    }
                    val reply = chain.proceed()
                    if (key != null && reply != null) {
                        cache[key] = Entry(reply, now)
                    }
                    reply
                }
        }.onSuccess {
            Logger.i(TAG, "on-demand components armed (sync download + 10min reply cache)")
        }.onFailure {
            Logger.w(TAG, "on-demand components hook failed: ${it.javaClass.simpleName}")
        }
    }

    /** `type|ver` —— 反射拿 proto 的 getter，拿不到就返回 null（等于不缓存）。 */
    private fun keyOf(req: Any?): String? {
        if (req == null) return null
        val type = runCatching { req.javaClass.getMethod("getType").invoke(req) as? String }
            .getOrNull()
        val ver = runCatching { req.javaClass.getMethod("getVer").invoke(req) as? String }
            .getOrNull()
        if (type.isNullOrEmpty()) return null
        return type + "|" + (ver ?: "")
    }
}
