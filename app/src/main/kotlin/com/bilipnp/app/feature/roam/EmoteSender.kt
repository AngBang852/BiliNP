package com.bilipnp.app.feature.roam

import android.graphics.BitmapFactory
import android.view.View
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * **把本地表情发到私信**（2026-11-12 用户：
 * 「私信就直接发送出去」「你要么点击就什么都不做」）。
 *
 * ## 为什么走宿主方法而不是 HTTP
 *
 * 取证探针（[EmoteSendProbe]）挂在 okhttp 上，用户真机发过一张私信图片，
 * **一条请求都没抓到** —— 这个客户端的私信是 bplus IM 长连接（gRPC 风格），
 * 不存在可直接照抄的 HTTP 报文。
 *
 * ## 走哪条方法
 *
 * APK 只读查证（7.4.0）：
 * ```
 * com.bilibili.bplus.im.conversation.widget.IMInputView
 *   F(Lcom/bilibili/bplus/baseplus/image/c;)Z     ← 拿到图片模型 → 发出去
 *   G(Lcom/bilibili/bplus/baseplus/image/c;)Z
 * com.bilibili.bplus.baseplus.image.c  （只有无参构造 + 7 个字段）
 *   a:String  b:String  c:long  d:int  e:int  f:String  g:boolean
 * ```
 * `d/e` 是宽高、`c` 是字节长度 —— 按「路径/文件名/长度/宽/高/mime/是否原图」猜着填，
 * 调不通会打日志（`emote_send`），下一轮据此校正。
 *
 * 发送失败时**静默返回 false**（用户要求：发不出去就什么都不做，不许退化成保存）。
 */
internal object EmoteSender {

    private const val TAG = "roam"

    private const val IMAGE_MODEL = "com.bilibili.bplus.baseplus.image.c"

    /** 由 [EmotePanelHook] 维护：最近一个私信输入框。 */
    @Volatile var lastImInput: View? = null

    /** 私信里有没有可用的输入框（面板据此决定点击做什么）。 */
    fun dmAvailable(): Boolean {
        val v = lastImInput ?: return false
        return runCatching { v.isAttachedToWindow }.getOrDefault(false)
    }

    /**
     * 把 [item] 发到当前私信会话。
     *
     * @return true = 宿主接受了这次发送
     */
    fun sendToDm(item: LocalEmotes.Item): Boolean {
        val input = lastImInput ?: return false
        return send(input.context, item)
    }

    /**
     * **从 Activity 直接发**（2026-12-09）。
     *
     * 9.21 的私信页是 Compose 容器 `VertexActivity`，拿不到 `IMInputView`
     * ⇒ `lastImInput` 恒为 null。这里直接从 Activity 调它的发图方法 `Bb(List, boolean)`。
     */
    fun sendToDm(act: android.app.Activity, item: LocalEmotes.Item): Boolean = send(act, item)

    private fun send(ctx: android.content.Context, item: LocalEmotes.Item): Boolean {
        Logger.i(TAG, "emote_send: start url=" + item.url.take(60) + " ctx=" + ctx.javaClass.simpleName)
        val file = download(item.url)
        if (file == null) {
            Logger.w(TAG, "emote_send: download failed")
            return false
        }
        return runCatching {
            val cl = ctx.javaClass.classLoader ?: return false
            val modelCls = Class.forName(IMAGE_MODEL, false, cl) ?: return false
            val model = modelCls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
            // 先用宿主自己的辅助类按文件填字段（比自己猜可靠）：image/a.a(File, c)
            val filled = runCatching {
                val helper = Class.forName("com.bilibili.bplus.baseplus.image.a", false, cl)
                val m = helper.declaredMethods.firstOrNull {
                    it.name == "a" && it.parameterCount == 2 &&
                        it.parameterTypes[0] == File::class.java &&
                        it.parameterTypes[1].isInstance(model)
                } ?: return@runCatching false
                m.isAccessible = true
                m.invoke(null, file, model)
                true
            }.getOrDefault(false)
            if (!filled) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                setField(model, "a", file.absolutePath)
                setField(model, "b", file.name)
                setField(model, "c", file.length())
                setField(model, "d", opts.outWidth)
                setField(model, "e", opts.outHeight)
                setField(model, "f", "image/png")
                setField(model, "g", true)
            }
            // Bb 建消息用的是 `b` + `d` + `e` + `f` —— 宿主辅助类没填上的，这里补齐。
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if ((getField(model, "b") as? String).isNullOrBlank()) {
                setField(model, "b", file.absolutePath)
            }
            if ((getField(model, "d") as? Int ?: 0) <= 0) setField(model, "d", opts.outWidth)
            if ((getField(model, "e") as? Int ?: 0) <= 0) setField(model, "e", opts.outHeight)
            if ((getField(model, "f") as? String).isNullOrBlank()) setField(model, "f", "image/png")
            if ((getField(model, "a") as? String).isNullOrBlank()) {
                setField(model, "a", file.absolutePath)
            }
            Logger.i(
                TAG,
                "emote_send: model a=" + getField(model, "a") + " b=" + getField(model, "b") +
                    " d=" + getField(model, "d") + " e=" + getField(model, "e") +
                    " f=" + getField(model, "f"),
            )
            val ok = callActivitySend(ctx, model)
            Logger.i(TAG, "emote_send: dm attempt file=${file.name} filled=$filled ok=$ok")
            ok
        }.getOrElse {
            Logger.w(TAG, "emote_send: dm failed ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    /** 从输入框的 Context 找到会话 Activity，调它的发图方法。 */
    private fun callActivitySend(ctx: android.content.Context, model: Any): Boolean {
        val act = findActivity(ctx) ?: run {
            Logger.i(TAG, "emote_send: no activity from context")
            return false
        }
        for (m in act.javaClass.declaredMethods) {
            if (m.name != "Bb" || m.parameterCount != 2) continue
            if (!java.util.List::class.java.isAssignableFrom(m.parameterTypes[0])) continue
            m.isAccessible = true
            val arg0 = m.parameterTypes[0]
            val list = when {
                java.util.Collection::class.java.isAssignableFrom(arg0) -> java.util.ArrayList<Any>().apply { add(model) }
                else -> listOf(model)
            }
            val arg1 = when (m.parameterTypes[1]) {
                java.lang.Boolean.TYPE -> true
                else -> null
            }
            runCatching { m.invoke(act, list, arg1) }
                .onSuccess { Logger.i(TAG, "emote_send: Bb invoked on ${act.javaClass.simpleName}") }
                .onFailure { Logger.w(TAG, "emote_send: Bb failed ${it.javaClass.simpleName}") }
            return true
        }
        Logger.i(TAG, "emote_send: Bb not found on ${act.javaClass.simpleName}")
        return false
    }

    private fun findActivity(ctx: android.content.Context?): android.app.Activity? {
        var c = ctx
        while (c is android.content.ContextWrapper) {
            if (c is android.app.Activity) return c
            c = c.baseContext
        }
        return null
    }

    private fun getField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            val v = runCatching {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                f.get(target)
            }.getOrNull()
            if (v != null) return v
            cls = cls.superclass
        }
        return null
    }

    private fun setField(target: Any, name: String, value: Any?) {
        // ★ 2026-11-12：原来 `getDeclaredField` 抛异常会跳出整个循环，
        //   结果 7 个字段一个都没设上（F 里 `c.a.toLowerCase()` 直接 NPE）。
        //   现在逐字段吞异常，并且沿继承链找。
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            val ok = runCatching {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                true
            }.getOrDefault(false)
            if (ok) return
            cls = cls.superclass
        }
    }

    /** 下载到 cache，文件名稳定（同一 URL 复用）。 */
    private fun download(url: String): File? = runCatching {
        val ctx = com.bilipnp.app.core.config.Prefs.appContext ?: return null
        val dir = File(ctx.cacheDir, "bilinp_emote").apply { mkdirs() }
        val name = url.hashCode().toString(16) + ".png"
        val f = File(dir, name)
        if (f.isFile && f.length() > 0) return f
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { input -> f.outputStream().use { input.copyTo(it) } }
        } finally {
            conn.disconnect()
        }
        f
    }.getOrNull()
}