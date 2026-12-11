package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * **装扮详情页自动抓取**（2026-11-08，第三版，走 JS 桥）。
 *
 * 前两版都失败的原因：装扮详情页是 **h5 页面**，数据不走 App 的 okhttp（也没有
 * `/x/garb/v2/mall/suit/detail` 这个字符串 —— dex 里查不到），所以监听网络永远没反应。
 *
 * 真正的中转点在 JS 桥：
 * ```
 * tv.danmaku.bili.ui.garb.GarbJsBridgeCallHandler#l(
 *     Activity, GarbData$GarbDetail, String, boolean)
 * ```
 * 网页把当前装扮的 `GarbDetail` 交给原生时必然经过它。钩住它、把对象用 fastjson
 * 序列化后存进主题库 —— 用户点进装扮页就自动收下，不需要按钮、不需要填 id。
 */
internal object GarbBridgeCapture {

    private const val TAG = "roam"
    private const val F = "roam.garb_bridge"
    private const val SITE = 148
    private const val SIG = "roam.garb_bridge(GarbJsBridgeCallHandler#l)"
    private const val HANDLER = "tv.danmaku.bili.ui.garb.GarbJsBridgeCallHandler"
    private const val FASTJSON = "com.alibaba.fastjson.JSON"

    @Volatile private var toJson: java.lang.reflect.Method? = null

    fun install(xp: XposedInterface, cl: ClassLoader) {
        // 2026-11-08 诊断：先看清宿主给 h5 页注册了哪些 JS 桥（名字 + 类名），
        // 才能确定装扮页真正走的是哪个对象。
        runCatching {
            val wv = Class.forName("android.webkit.WebView", false, cl)
            val m = wv.getMethod(
                "addJavascriptInterface", Any::class.java, String::class.java,
            )
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    runCatching {
                        val name = chain.getArg(1) as? String ?: "-"
                        val obj = chain.getArg(0)
                        Logger.i(TAG, "js_bridge: " + name + " <- " + (obj?.javaClass?.name ?: "null"))
                    }
                    chain.proceed()
                }
        }

        val cls = runCatching { Class.forName(HANDLER, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "garb_bridge: handler class missing")
            return
        }
        val jsonCls = runCatching { Class.forName(FASTJSON, false, cl) }.getOrNull()
        toJson = runCatching { jsonCls?.getMethod("toJSONString", Any::class.java) }.getOrNull()

        var armed = 0
        for (m in runCatching { cls.declaredMethods }.getOrDefault(emptyArray())) {
            // 抓所有「参数里带 GarbDetail」的方法：不同版本方法名会变，按类型认最稳
            val hasDetail = m.parameterTypes.any { it.name.contains("GarbDetail") }
            if (!hasDetail) continue
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG + "/" + m.name))
                    .intercept { chain ->
                        runCatching { capture(chain.args) }
                        chain.proceed()
                    }
            }.isSuccess
            if (ok) armed++
        }
        HookRegistry.register(F, SITE, SIG, resolved = armed > 0, armed = armed > 0,
            reason = if (armed > 0) "armed on $HANDLER" else "no GarbDetail param method")
        Logger.i(TAG, "garb_bridge: armed=$armed")
    }

    /** 把参数里的 GarbDetail 序列化后入库。 */
    private fun capture(args: List<Any?>?) {
        val detail = args?.firstOrNull { it != null && it.javaClass.name.contains("GarbDetail") } ?: return
        val m = toJson ?: return
        val text = runCatching { m.invoke(null, detail) as? String }.getOrNull() ?: return
        if (text.isBlank()) return
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return

        // 字段名按 B 站习惯（snake_case），缺什么就退什么
        val itemId = obj.optLong("item_id", obj.optLong("itemId", obj.optLong("id", 0L)))
        val name = obj.optString("name", "")
        Logger.i(TAG, "garb_bridge: detail len=" + text.length + " id=" + itemId + " nameLen=" + name.length)

        if (itemId <= 0L) return
        val payload = JSONObject()
        payload.put("id", itemId)
        payload.put("item_id", itemId)
        payload.put("name", name)
        obj.optJSONObject("properties")?.let {
            payload.put("properties", it)
            payload.put("ver", it.optLong("ver", 0L))
        }
        val saved = ThemeLibrary.save(payload.toString(), name.ifBlank { "item_$itemId" }) ?: return
        runCatching {
            android.widget.Toast.makeText(
                Prefs.appContext,
                "已获取「$saved」，去 美化→本地装扮 应用",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }
}
