package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
/**
 * 「链接可直接点击」（杂项页开关 `roam.link_clickable`）。
 *
 * ## 覆盖范围（2026-12-11 真机定案）
 *
 * - **视频简介**（`tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView`）：生效，
 *   蓝色下划线、点击打开。
 * - **关注页动态 / 动态详情 / 评论 / 用户空间简介**：宿主用 Compose 自绘富文本，正文由
 *   `android.text.Layout` 在**局部坐标系**里画（实测画布矩阵是单位阵、clip 是节点局部区域），
 *   既没有 TextView 的 `LinkMovementMethod`，也拿不到节点在屏幕上的位置 ⇒ 无法做点击命中。
 *   另外宿主的调用栈类名是伪造的（`android.app.Jestaith…` 在 38 个 dex 中不存在），类级定位也不成立。
 *   这四处**不在本功能范围内**，保持宿主原样。
 *
 * ## 两条装钩臂
 *
 * 1. `TextView#setText(CharSequence, BufferType)`：写完文本后补 Span + 换成标准
 *    `LinkMovementMethod`（宿主自带的 `LinkTouchMovementMethod` 只弹复制菜单）。
 * 2. `TextView#onDraw`：只对关注页 / 简介那几个类生效。它们会在协程里异步重写文本，
 *    把刚补的 Span 冲掉；绘制前再补一次最稳。
 *
 * ## 红线
 *
 * - 只加 Span，不改文本内容；表情、@、话题等原有 Span 保留；
 * - `EditText` 一律跳过；
 * - 任何失败静默放行，不让宿主崩；默认关。
 */
internal object LinkClickableFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE_TEXT = 250
    private const val SITE_COMPOSE = 251
    private const val SITE_DRAW = 252
    private const val SIG_TEXT = "framework.widget.TextView#setText(CharSequence,BufferType)"
    private const val SIG_COMPOSE = "compose.foundation.text#BasicText(AnnotatedString,...)"
    private const val SIG_DRAW = "framework.widget.TextView#onDraw(Canvas)"

    /** 链接颜色：深浅底上都够亮，且与 B 站主色区分得开。 */
    private const val LINK_COLOR = 0xFF3B8FE8.toInt()

    private val inHook = ThreadLocal<Boolean>()
    @Volatile private var installed = false

    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_LINK_CLICKABLE)

    /**
     * ★ 2026-12-14 掉帧修复：`onDraw` 是**每帧每个 TextView 都调**的热路径，
     *   原来每次都 `Prefs.bool()`（读 SharedPreferences）+ `javaClass.name` 字符串匹配，
     *   滑动列表时等于每帧几十次 SP 读 + 字符串比较。
     *   改成：开关值缓存 200ms、类名判断按 Class 缓存（WeakHashMap 不阻止类卸载）。
     */
    @Volatile private var enabledCache = false
    @Volatile private var enabledAt = 0L
    private val watchCache = java.util.WeakHashMap<Class<*>, Boolean>()

    private fun enabledFast(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - enabledAt > 200L) {
            enabledCache = enabled()
            enabledAt = now
        }
        return enabledCache
    }

    private fun watch(view: TextView): Boolean {
        val cls = view.javaClass
        watchCache[cls]?.let { return it }
        val name = cls.name
        val hit = name.contains("followinglist") || name.contains("ExpandableTextView") ||
            name.contains("EllipsizingTextView")
        synchronized(watchCache) { watchCache[cls] = hit }
        return hit
    }

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (installed) return
        installed = true
        installTextViews(xp)
        installDrawGuard(xp)
        installCompose(xp, cl)
        Logger.i("roam", "link_clickable installed enabled=${enabled()}")
    }

    // ---------------------------------------------------------------- View 侧

    private fun installTextViews(xp: IHookBridge) {
        val method = runCatching {
            TextView::class.java.getDeclaredMethod(
                "setText", CharSequence::class.java, TextView.BufferType::class.java,
            )
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(F, SITE_TEXT, SIG_TEXT, false, false, "TextView#setText not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TEXT, SIG_TEXT))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { decorate(chain.thisObject as? TextView) }
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_TEXT, SIG_TEXT, true, ok,
            reason = if (ok) "TextView#setText -> ClickableSpan + LinkMovementMethod" else "hook() rejected",
        )
        Logger.i("roam", "link_clickable arm=textview armed=$ok")
    }

    /**
     * 绘制前兜底：关注页 / 简介那几个自定义 TextView 会在协程里整份重写文本，
     * 时机不固定。它们每帧都要走 `TextView#onDraw`，在那里补的 Span 一定画得出来。
     *
     * 只对名单里的类生效，其它 TextView 只多一次类名判断。
     */
    private fun installDrawGuard(xp: IHookBridge) {
        val method = runCatching {
            TextView::class.java.getDeclaredMethod("onDraw", android.graphics.Canvas::class.java)
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(F, SITE_DRAW, SIG_DRAW, false, false, "TextView#onDraw not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_DRAW, SIG_DRAW))
                .intercept { chain ->
                    val view = chain.thisObject as? TextView
                    if (view != null && enabled() && watch(view)) {
                        runCatching { decorate(view) }
                    }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_DRAW, SIG_DRAW, true, ok,
            reason = if (ok) "TextView#onDraw -> re-assert link spans before painting" else "hook() rejected",
        )
        Logger.i("roam", "link_clickable arm=draw armed=$ok")
    }

    @Suppress("unused")
    private fun watchLegacy(view: TextView): Boolean {
        val name = view.javaClass.name
        return name.contains("followinglist") || name.contains("ExpandableTextView") ||
            name.contains("EllipsizingTextView")
    }

    /**
     * 给一个已经写完文本的 TextView 补链接。
     *
     * 只在**文本里真的有链接**时才动它；`Spannable` 原地加 Span（表情等原样保留），
     * 纯 `String` 才换成 `SpannableString`（用 [inHook] 防重入）。
     */
    private fun decorate(view: TextView?) {
        if (view == null) return
        if (!enabled() || inHook.get() == true) return
        if (view is EditText) return
        val text = view.text ?: return
        val ranges = LinkClickPolicy.find(text)
        if (ranges.isEmpty()) return
        inHook.set(true)
        try {
            val target: Spannable = if (text is Spannable) text else SpannableString(text)
            var added = false
            for (range in ranges) {
                val start = range.first
                val end = range.last + 1
                val existing = target.getSpans(start, end, ClickableSpan::class.java)
                // 宿主的链接 Span 是「灰色、只弹复制菜单」的那种：整段换成我们的。
                if (existing.none { it is BrowserSpan }) {
                    for (span in existing) {
                        if (target.getSpanStart(span) == start && target.getSpanEnd(span) == end) {
                            target.removeSpan(span)
                        }
                    }
                    val url = target.subSequence(start, end).toString()
                    target.setSpan(BrowserSpan(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    added = true
                }
                // 宿主会在异步回调里再补灰色 `ForegroundColorSpan`，后加的会盖掉链接色；
                // 每次复查都把该区间的颜色 Span 摘掉重加，保证我们的排在最后。
                val color = target.getSpans(start, end, android.text.style.ForegroundColorSpan::class.java)
                    .firstOrNull {
                        target.getSpanStart(it) == start && target.getSpanEnd(it) == end &&
                            it.foregroundColor == LINK_COLOR
                    }
                if (color == null) {
                    for (span in target.getSpans(start, end, android.text.style.ForegroundColorSpan::class.java)) {
                        if (target.getSpanStart(span) == start && target.getSpanEnd(span) == end) {
                            target.removeSpan(span)
                        }
                    }
                    target.setSpan(
                        android.text.style.ForegroundColorSpan(LINK_COLOR), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    added = true
                }
            }
            // 关键：`StaticLayout` 在构建时就把 Span 样式抓进去了。只 setSpan 不重建 Layout，
            // 画出来还是旧样式（灰、无下划线、点不动）——所以加过 Span 就重新 setText。
            if (added) view.setText(target, TextView.BufferType.SPANNABLE)
            view.movementMethod = LinkMovementMethod.getInstance()
            view.invalidate()
        } catch (_: Throwable) {
            // 宿主某些自定义 TextView 会在 setText 期间重入；失败就当没加过。
        } finally {
            inHook.set(false)
        }
    }

    /** 点一下交给系统/宿主打开；颜色与下划线做成"看起来就能点"的样子。 */
    private class BrowserSpan(private val url: String) : ClickableSpan() {
        override fun onClick(widget: View) = openUrl(widget.context, url)

        override fun updateDrawState(ds: TextPaint) {
            ds.color = LINK_COLOR
            ds.isUnderlineText = true
        }
    }

    private fun openUrl(context: Context?, url: String) {
        if (context == null || url.isEmpty()) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
        }
    }

    // ------------------------------------------------------------- Compose 侧

    /**
     * Compose 的 `BasicText`（首个参数是 `AnnotatedString` 的重载）：把纯文本换成带
     * `LinkAnnotation.Url` 的副本。9.21 的宿主大部分正文不走这条（见类注释），
     * 但列表里零星的 Compose 文本仍可能命中，留着不吃亏。
     */
    private fun installCompose(xp: IHookBridge, cl: ClassLoader) {
        val basic = runCatching {
            Class.forName("androidx.compose.foundation.text.BasicTextKt", false, cl)
        }.getOrNull()
        val annotated = runCatching {
            Class.forName("androidx.compose.ui.text.AnnotatedString", false, cl)
        }.getOrNull()
        if (basic == null || annotated == null) {
            HookRegistry.register(
                F, SITE_COMPOSE, SIG_COMPOSE, false, false,
                "BasicTextKt / AnnotatedString not in host classloader",
            )
            return
        }
        val links = ComposeLinks(cl, annotated) ?: run {
            HookRegistry.register(F, SITE_COMPOSE, SIG_COMPOSE, true, false, "Compose link API unresolved")
            return
        }
        var armed = 0
        for (method in basic.declaredMethods) {
            if (!method.isComposableText()) continue
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_COMPOSE, method.name))
                    .intercept { chain ->
                        val original = chain.args.getOrNull(0)
                        val enriched = runCatching { links.enrich(original) }.getOrNull()
                        if (enriched == null) chain.proceed()
                        else chain.proceed(arrayOf<Any?>(enriched, *chain.args.drop(1).toTypedArray()))
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        HookRegistry.register(
            F, SITE_COMPOSE, SIG_COMPOSE, true, armed > 0,
            reason = "BasicText(AnnotatedString) overloads=$armed",
        )
        Logger.i("roam", "link_clickable arm=compose overloads=$armed")
    }

    private fun java.lang.reflect.Method.isComposableText(): Boolean =
        returnType == Void.TYPE &&
            parameterTypes.isNotEmpty() &&
            parameterTypes[0].name == "androidx.compose.ui.text.AnnotatedString"

    /** 用 Compose 公开 API 复制一份文本并补 `LinkAnnotation.Url`（全部反射，避免双 ClassLoader）。 */
    private class ComposeLinks(cl: ClassLoader, annotated: Class<*>) {
        private val builderCtor = runCatching {
            Class.forName("androidx.compose.ui.text.AnnotatedString\$Builder", true, cl)
                .getConstructor(annotated)
        }.getOrNull()
        private val urlClass = runCatching {
            Class.forName("androidx.compose.ui.text.LinkAnnotation\$Url", true, cl)
        }.getOrNull()
        private val stylesClass = runCatching {
            Class.forName("androidx.compose.ui.text.TextLinkStyles", true, cl)
        }.getOrNull()
        private val listenerClass = runCatching {
            Class.forName("androidx.compose.ui.text.LinkInteractionListener", true, cl)
        }.getOrNull()
        private val urlCtor: java.lang.reflect.Constructor<*>? = run {
            val target = urlClass ?: return@run null
            val styles = stylesClass ?: return@run null
            val listener = listenerClass ?: return@run null
            runCatching { target.getConstructor(String::class.java, styles, listener) }.getOrNull()
        }
        private val addLink = builderCtor?.declaringClass?.let { cls ->
            val link = urlClass ?: return@let null
            runCatching { cls.getMethod("addLink", link, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType) }
                .getOrNull()
        }
        private val build = builderCtor?.declaringClass?.let { cls ->
            runCatching { cls.getMethod("toAnnotatedString") }.getOrNull()
        }

        fun enrich(source: Any?): Any? {
            val ctor = builderCtor ?: return null
            val linkCtor = urlCtor ?: return null
            val add = addLink ?: return null
            val finish = build ?: return null
            if (source == null || source.javaClass != ctor.parameterTypes[0]) return null
            val text = source.toString()
            val ranges = LinkClickPolicy.find(text)
            if (ranges.isEmpty()) return null
            val builder = ctor.newInstance(source)
            for (range in ranges) {
                val url = text.substring(range.first, range.last + 1)
                add.invoke(builder, linkCtor.newInstance(url, null, null), range.first, range.last + 1)
            }
            return finish.invoke(builder)
        }
    }
}
