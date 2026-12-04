package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * 9.20 空间页是 HiloWebView（H5）。H5 的投稿列表通过宿主原生
 * `HiloHttpService`（`com.bilibili.common.hilowebview.http.a#p8`）拿响应，
 * 这里在响应交给网页之前读一遍 JSON，把带 `bvid + title` 的对象补上
 * `cover_left_text`（B 站卡片原生角标字段），网页照常渲染即可显示标签。
 *
 * 关键：**必须把原 InputStream 换成复制后的新流**，否则网页拿到的响应为空。
 */
internal object HiloHttpTags {

    private const val IMPL = "com.bilibili.common.hilowebview.http.a"
    private const val RESP = "com.bilibili.common.hilowebview.http.e\$b"
    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val SITE = 6

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(IMPL, false, cl) }.getOrNull() ?: run {
            Logger.i("sponsor", "hilo tags: impl not found")
            return
        }
        val respCls = runCatching { Class.forName(RESP, false, cl) }.getOrNull()
        val ctor = respCls?.constructors?.firstOrNull { it.parameterCount == 4 }
        var ok = false
        for (name in listOf("p8", "Z4")) {
            val m = cls.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == 2
            } ?: continue
            m.isAccessible = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "hilo.http.tags#$name"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val out = runCatching { rewrite(chain.getArg(0), r, ctor) }.getOrNull()
                        out ?: r
                    }
                ok = true
            }.onFailure { Logger.d("sponsor", "hilo tags $name: ${it.javaClass.simpleName}") }
        }
        Logger.i("sponsor", "hilo tags armed=$ok ctor=${ctor != null}")
    }

    /** 解析上限：超过就只重建、不解析（避免把几十 MB 的 JSON 全量遍历）。 */
    private const val MAX_PARSE_BYTES = 2 * 1024 * 1024

    private fun rewrite(req: Any?, resp: Any?, ctor: java.lang.reflect.Constructor<*>?): Any? {
        if (req == null || resp == null || ctor == null) return null
        // 只处理空间/投稿接口，避免动别的 H5 页面。
        //
        // ★ 2026-12-04 修：原条件是
        //   `contains("/x/space") || contains("arc/search") || contains("space")` ——
        //   最后一个裸 `"space"` 让前两个形同虚设：任何带 space 的 URL
        //   （`workspace`、`namespace`、`/x/v2/space/*` 之外的各种 H5 请求）都会命中，
        //   然后对整份 JSON 做全树遍历。现在收窄成真正的路径片段。
        val uri = runCatching { CompatReflect.getField(req, "a")?.toString().orEmpty() }.getOrNull().orEmpty()
        val lower = uri.lowercase()
        val isSpace = lower.contains("/x/space") ||
            lower.contains("/x/v2/space") ||
            lower.contains("/space/") ||
            lower.contains("arc/search")
        if (!isSpace) return null
        val respCls = ctor.declaringClass
        if (!respCls.isInstance(resp)) return null
        val stream = runCatching { CompatReflect.getField(resp, "d") as? java.io.InputStream }.getOrNull() ?: return null
        // 读到上限为止；超限时**不解析**，但仍要把「已读 + 剩余」拼回去（见下面的 overflow 分支）
        val head = ByteArrayOutputStream()
        var total = 0
        var overflow = false
        runCatching {
            val buf = ByteArray(8 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_PARSE_BYTES) {
                    overflow = true
                    break
                }
                head.write(buf, 0, n)
            }
        }.getOrElse { return null }
        val bytes = head.toByteArray()
        if (overflow) {
            // 原流已被读掉前 MAX_PARSE_BYTES 字节：拼回完整流再重建，宿主拿到的内容不变
            val merged = java.io.SequenceInputStream(java.io.ByteArrayInputStream(bytes), stream)
            val code = runCatching { (CompatReflect.getField(resp, "a") as? Number)?.toInt() ?: 200 }
                .getOrDefault(200)
            val msg = runCatching { CompatReflect.getField(resp, "b")?.toString().orEmpty() }.getOrNull().orEmpty()
            @Suppress("UNCHECKED_CAST")
            val headers = runCatching { CompatReflect.getField(resp, "c") as? Map<String, String> }
                .getOrNull() ?: emptyMap()
            Logger.w("sponsor", "hilo tags: body over $MAX_PARSE_BYTES, skip parse")
            return runCatching { ctor.newInstance(code, msg, headers, merged) }.getOrNull()
        }
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return null
        var changed = false
        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root != null) {
            val labels = VideoLabelCache.snapshot()
            val visit = object {
                fun walk(o: Any?) {
                    when (o) {
                        is JSONObject -> {
                            val bv = o.optString("bvid", "")
                            val title = o.optString("title", "")
                            if (bv.startsWith("BV")) {
                                if (title.isNotBlank()) HomeFeedLabels.rememberTitle(title, bv)
                                val cat = labels[bv]
                                if (cat != null) {
                                    val label = SponsorCategory.of(cat)?.label
                                    if (label != null && o.optString("cover_left_text", "") != label) {
                                        o.put("cover_left_text", label)
                                        changed = true
                                    }
                                }
                            }
                            val keys = o.keys()
                            while (keys.hasNext()) walk(o.opt(keys.next()))
                        }
                        is JSONArray -> for (i in 0 until o.length()) walk(o.opt(i))
                    }
                }
            }
            visit.walk(root)
        }
        // 无论改没改，都必须返回新流（原流已被读空）
        val code = runCatching { (CompatReflect.getField(resp, "a") as? Number)?.toInt() ?: 200 }.getOrDefault(200)
        val msg = runCatching { CompatReflect.getField(resp, "b")?.toString().orEmpty() }.getOrNull().orEmpty()
        @Suppress("UNCHECKED_CAST")
        val headers = runCatching { CompatReflect.getField(resp, "c") as? Map<String, String> }.getOrNull()
            ?: emptyMap()
        val newBytes = if (changed && root != null) root.toString().toByteArray(Charsets.UTF_8) else bytes
        val newResp = ctor.newInstance(code, msg, headers, ByteArrayInputStream(newBytes))
        if (changed) Logger.i("sponsor", "hilo tags: patched space json bytes=${newBytes.size}")
        return newResp
    }
}
