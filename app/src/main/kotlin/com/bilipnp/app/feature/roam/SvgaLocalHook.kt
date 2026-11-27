package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileInputStream

/**
 * **点赞动效（SVGA）本地替换**（2026-11-23）。
 *
 * ## 实测链路
 *
 * 真机探针（`probe/svga.txt`）抓到点赞时走的是：
 *
 * ```
 * SVGAParser.parse/2 <- https://i0.hdslb.com/bfs/garb/item/bc037f95….bin
 * SVGAParser.parse/3 <- 同上
 * ```
 *
 * 也就是说：宿主把**账号当前装备的** thumbup（`image_ani`，`.bin`）直接交给
 * `SVGAParser.parse(String url, …)` 解析播放。它既不经过 `ImageRequestBuilder`，
 * 也不走 `load_equip` 缓存 —— 所以前面两套替换都对它无效。
 *
 * ## 做法
 *
 * 在 `parse(String url, …)` 里：当 thumbup 开关打开、且 url 是
 * `/bfs/garb/item/` 下的 `.bin`（装扮动效）时，**改用本地动效文件**调同一个
 * `parse(InputStream, String, ParseCompletion)` 重载，原调用直接短路。
 *
 * 缓存 key 仍用原 url，避免宿主缓存串味。
 */
internal object SvgaLocalHook {

    private const val TAG = "roam"
    private const val F = "roam.svga_local"
    private const val SITE = 158
    private const val SIG = "roam.svga_local(SVGAParser.parse garb .bin)"
    private const val PARSER = "com.opensource.svgaplayer.SVGAParser"

    @Volatile
    private var hits = 0

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(PARSER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $PARSER")
            return
        }
        // 找到「从 InputStream 解析」的重载，用来喂本地文件
        val streamParse = runCatching {
            cls.declaredMethods.firstOrNull { m ->
                m.name == "parse" && m.parameterCount == 3 &&
                    java.io.InputStream::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.parameterTypes[1] == String::class.java
            }
        }.getOrNull()
        if (streamParse == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "parse(InputStream,String,…) not found")
            return
        }
        streamParse.isAccessible = true

        var armed = 0
        for (m in runCatching { cls.declaredMethods.toList() }.getOrDefault(emptyList())) {
            if (m.name != "parse") continue
            val p0 = m.parameterTypes.getOrNull(0) ?: continue
            if (p0 != String::class.java && p0 != java.net.URL::class.java) continue
            // 最后一个参数是回调
            if (!m.parameterTypes.last().name.contains("ParseCompletion")) continue
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG + "#" + m.parameterCount))
                    .intercept { chain ->
                        val raw = runCatching { chain.getArg(0)?.toString() }.getOrNull()
                        val local = if (raw != null) pickLocal(raw) else null
                        if (local == null) {
                            chain.proceed()
                        } else {
                            val self = chain.getThisObject()
                            val callback = chain.getArg(m.parameterCount - 1)
                            val okParse = runCatching {
                                streamParse.invoke(self, FileInputStream(local), raw, callback)
                            }.isSuccess
                            if (hits++ < 6) {
                                Logger.i(
                                    TAG,
                                    "svga_local: " + (if (okParse) "replaced" else "failed") +
                                        " -> " + local.name,
                                )
                            }
                            if (okParse) null else chain.proceed()
                        }
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        HookRegistry.register(
            F, SITE, SIG, true, armed > 0,
            reason = if (armed > 0) "armed=$armed parse entries" else "no entry hooked",
        )
        Logger.i(TAG, "svga_local: armed=" + armed)
    }

    /** 只替换「装扮动效」：thumbup 开、url 是 garb 下的 `.bin`。 */
    private fun pickLocal(url: String): File? {
        if (!RoamFeature.enabled()) return null
        if (!LocalGarbAssets.isOn("thumbup")) return null
        if (!url.contains("/bfs/garb/")) return null
        if (!url.substringBefore('?').endsWith(".bin", true)) return null
        return LocalGarbAssets.animationFile("thumbup")
    }
}
