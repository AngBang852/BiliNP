package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「头像挂件 → 图层叠画」子系统（2026-12-31 审核修复 P2-2：从 PendantFeature.kt 整体搬出，
 * 60 个成员 / 约 1000 行）。
 *
 * 内容：installLayerAvatar / installLayerDraw、drawPendantOverlay、scanPendantLayers /
 * scanPendantRectLayers / pendantLayerRect / fitRect / layerIsPendant、triggerPendantLoad /
 * decodeDrawable / startAnimated、rewriteLayerModel / walkLayerGroup、pendantState、enabled、
 * registerIfMine / registerProbe / allowOverlay、probeFile、rewrite、isAvatarUrl、Plan / plan、
 * 各诊断计数与状态字段。
 * 原 PendantFeature 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object PendantLayer {

    internal const val TAG = "roam"

    internal const val F = "roam.pendant"

    internal const val SITE = 151

    /**
     * **第三个入口**（2026-12-06 真机取证，9.21 我的页真正走的渲染引擎）。
     *
     * 9.21 把「我的」页头像从 `PendantAvatarView` 换成了**分层渲染引擎**：
     *
     * ```
     * com.bilibili.lib.avatar.layers.LayerAvatarView#show(gdb gdbVar, Map map)
     *   → 图层模型：gdb = { mid, containerSize, layers: List<zv01>, fallbackLayers: zv01? }
     *         zv01 = { groupId, layers: List<rv01>, groupMask, isCriticalGroup }
     *         rv01 = { layerId, visible, generalSpec, config: tv01, resource: gw01 }
     *         tv01 = { isCritical, allowOverPaint, tags: Map<String, LayerTagConfig>, mask }
     *         gw01 = { getResType() }   ← Image=rvu0 / Animation=bo8 / NativeDraw=jo90 …
     * ```
     *
     * **挂件图层**由 `tv01.tags` 里 `ConfigKey.Pendant`（字符串 `"PENDENT_LAYER"`，
     * 注意宿主拼写是 PEND**E**NT）标识；图片资源是 `rvu0`（`ResType.Image`），
     * 内层 `fst0` 是 `k0x2`（`UrlResource`），**字段 `a` 就是图片 URL**。
     *
     * 这就是为什么「旧钩子全中、头像框没换」：`PendantAvatarFrameLayout` /
     * `PendantAvatarView` 在 9.21 我的页里都是 `vis=8`（GONE），
     * 真正显示的是 `LayerAvatarView#layer_avatar`，而旧实现一个入口都没挂上它。
     */
    private const val LAYER_VIEW = "com.bilibili.lib.avatar.layers.LayerAvatarView"

    private const val SIG_LAYER = "roam.pendant(LayerAvatarView#show)"


    /**
     * **最稳的挂件替换入口**（2026-12-07 结论，替代走不通的「改图层模型」）。
     *
     * 钩 `LayerAvatarView#onDraw(Canvas)`：宿主按图层模型画完头像与各插件后，
     * 拦截器里 `chain.proceed()` 返回，再把我们的挂件位图（从 `roam.pendant_url`
     * 下载并缓存）按头像区等比缩放、居中叠画在最上层。
     *
     * 为什么放弃「改图层模型」：`gdb` 里挂件图层的资源字段 `bo8.a`（`fst0`）是
     * **空占位**，官方模型里没有 URL 可改；而 `defpackage.k0x2` 的 Class 在 LSPosed
     * 下模块 ClassLoader 看不到，`Class.forName` 三种方式全部 ClassNotFoundException，
     * 模型里也扫不到现成 `k0x2` 实例可借类。叠画完全不碰这些，稳。
     */
    private const val SIG_LAYER_DRAW = "roam.pendant(LayerAvatarView#onDraw)"

    /** 挂件图层标签键（`ConfigKey.Pendant.getKey()`，宿主拼写 PENDENT）。 */
    internal const val LAYER_TAG_PENDANT = "PENDENT_LAYER"


    /** 探针总开关（2026-12-14 默认关闭：热路径上的同步文件 I/O）。 */
    private const val PENDANT_PROBE = false


    /** 可配置的键：挂件图 URL。 */
    const val K_PENDANT_URL = "roam.pendant_url"

    const val K_PENDANT_ON = "roam.pendant_on"


    /**
     * 旧版本「我的主题 → XX」子页的开关写的是 `roam.on.<分类>`，而挂件判定读的是
     * [K_PENDANT_ON] —— 两个键各写各的，开关永远是假的。现在两边都认；
     * 新写入统一到 [K_PENDANT_ON]（子页开关已同步改）。
     */
    internal const val K_LEGACY_ON = "roam.on.pendant"


    /** 字段定位结果（install 时算一次，hook 里直接用）。 */
    internal class Plan(
        /** 挂件图字段：`b`（大挂件）、`f`（小挂件），名字对不上时退化成「非头像 String」。 */
        val urlFields: List<Field>,
        /** 形态字段 `o`（唯一 primitive int）。 */
        val formField: Field?,
        /** `g`：小挂件开关（Boolean，宿主默认 null）。 */
        val smallFlag: Field?,
        /** `h`：挂件动图自动播放（Boolean，宿主默认 TRUE）。 */
        val autoPlay: Field?,
    )

    @Volatile

    internal var plan: Plan? = null


    internal val hitCount = AtomicInteger(0)

    internal val missCount = AtomicInteger(0)


    /**
     * **挂件位图缓存**（URL → Bitmap），供 [drawPendantOverlay] 叠画用。
     *
     * `onDraw` 每帧都可能被调，绝不能每帧都去下载；同一 URL 只下一次，
     * 下载完缓存进这张表，后续帧直接取。
     */
    private val pendantBitmaps = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()


    /**
     * **挂件 Drawable 缓存**（URL → Drawable），动图优先用这张。
     *
     * `BitmapFactory.decodeStream` 只取首帧，动图（WebP/GIF/APNG）会变静帧。
     * API 28+ 用 `ImageDecoder.decodeDrawable` 解出 `AnimatedImageDrawable`，
     * 才能播动效；解不出来（或 API < 28）再回落到 [pendantBitmaps] 的静帧。
     */
    private val pendantDrawables = java.util.concurrent.ConcurrentHashMap<String, android.graphics.drawable.Drawable>()


    /** 正在下载的 URL 集合：`onDraw` 高频触发时用 `putIfAbsent` 去重，避免重复下载。 */
    private val pendantLoading = java.util.concurrent.ConcurrentHashMap<String, Boolean>()


    /** 叠画挂件位图用的 Paint：抗锯齿 + 位图过滤，缩放时不发糊。 */
    private val pendantPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
    }




    // enabled() 的 1 秒 TTL 缓存（2026-12-15）----
    // `ImageRequestBuilder#url` 每次图片请求都会进拦截器，而 `enabled()` 原来要读
    // 3 个 SharedPreferences 键（string + 2 bool）。真机 LSPosed 计量：该钩子 184µs/次、
    // 57 次/10s。1 秒内复用上一次判定，改开关最多延迟 1 秒生效（可接受）。
    @Volatile private var enabledCachedAt = 0L
    @Volatile private var enabledCached = false


    internal fun enabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - enabledCachedAt < 1000L) return enabledCached
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        // `/bfs/face/…` 是所有套装共用的默认头像（旧版本误当挂件图写进来过），
        // 这种值渲染出来就是"一张脸"而不是头像框，直接判为无效。
        val v = u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
        enabledCached = v
        enabledCachedAt = now
        return v
    }


    /** `LayerAvatarView#show` 命中计数（诊断用）。 */
    @Volatile
    private var showProbe = 0


    /**
     * 诊断写文件（绕开 `Logger` 的脱敏/去重，也不依赖 `Prefs.appContext`）。
     *
     * 2026-12-07：多次出现「改了但 probe 文件没生成」，根因是
     * `Prefs.appContext?.getExternalFilesDir("probe")` 在该进程为 null。
     * 这里直接写宿主外部目录（同 uid 可写），并保留模块目录兜底。
     */
    internal fun probeFile(name: String, text: String) {
        // ★★ 2026-12-14 性能：这里是**同步文件 I/O + 三个目录 mkdir/append**，
        //   而调用点在 `takeImageUrl`（486 次）、`setImageUrl`、`onDraw`（每帧）、
        //   `isMyAvatar`（每帧每头像）等热路径上。真机热点统计里
        //   `LayerAvatarView#onDraw` 我们自己 26.6ms/次、`GarbManager#getCurGarb`
        //   2.9ms/166 次，很大一部分就是这里。探针结论早已拿到，全部关闭。
        //   需要重新取证：把 PENDANT_PROBE 改成 true。
        if (!PENDANT_PROBE) return
        if (!com.bilipnp.app.core.util.DebugMode.on) return
        runCatching {
            val dirs = ArrayList<java.io.File>()
            runCatching { Prefs.appContext?.getExternalFilesDir("probe") }
                .getOrNull()?.let { dirs.add(it) }
            dirs.add(java.io.File("/sdcard/Android/data/tv.danmaku.bili/files/probe"))
            dirs.add(java.io.File("/storage/emulated/0/Android/data/tv.danmaku.bili/files/probe"))
            for (d in dirs) {
                val ok = runCatching {
                    d.mkdirs()
                    java.io.File(d, name).appendText(text)
                    true
                }.getOrDefault(false)
                if (ok) return
            }
        }
    }


    /** 允许叠画的 `gdb` 模型（评论区的自己的头像）。 */
    internal val allowOverlay = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Any, Boolean>(),
    )


    /**
     * `LayerAvatarView#show(gdb, Map)` 当下判断「这个模型是不是自己的」，
     * 是就登记进 [allowOverlay]，供 `onDraw` 叠画。
     *
     * 为什么不在 `onDraw` 里读：`show()` 里 `avatar = gdb` 之后 `loadAvatarItem`
     * 是**协程异步**的，`onDraw` 首次触发时字段可能还没稳定；
     * 而且评论列表复用视图时 `avatar` 会被反复改写。在 `show` 里判最准。
     */
    private fun registerIfMine(model: Any) {
        if (!enabled()) return
        val self = SelfMid.get()
        val mid = runCatching {
            model.javaClass.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.type == java.lang.Long.TYPE
            }?.also { it.isAccessible = true }?.getLong(model)
        }.getOrNull() ?: 0L
        val mine = self.isNotBlank() && mid.toString() == self
        val n = registerProbe.incrementAndGet()
        if (com.bilipnp.app.core.util.DebugMode.on && n <= 30) {
            com.bilipnp.app.core.util.Logger.i(
                "roam",
                "registerIfMine #" + n + " midLen=" + mid.toString().length + " selfMatch=" + mine,
            )
        }
        if (mine) allowOverlay.add(model)
    }


    /** `registerIfMine` 计数。 */
    private val registerProbe = AtomicInteger(0)


    /**
     * **9.21「我的」页的第三个入口：分层渲染引擎**（2026-12-06 实证）。
     *
     * 钩 `LayerAvatarView#show(gdb, Map)`，在图层模型里定位**挂件图层**
     * （`tv01.tags` 含 `ConfigKey.Pendant` = `"PENDENT_LAYER"`），把该图层的
     * 图片资源 URL 换成配置里的挂件 URL。
     *
     * 为什么旧钩子不生效：9.21 我的页头像实际是 `LayerAvatarView#layer_avatar`，
     * `PendantAvatarFrameLayout` / `PendantAvatarView` 都是 `vis=8`（GONE）——
     * 旧实现只挂了那两个隐藏视图，`LayerAvatarView` 一个入口都没有。
     */
    internal fun installLayerAvatar(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(LAYER_VIEW, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG_LAYER, false, false, "class not found: $LAYER_VIEW")
            Logger.w(TAG, "pendant: layer view class not found")
            return
        }
        // ★ 不按类名找 `gdb`：它和 `LayerAvatarView` 不在同一个 dex，
        //   `Class.forName("defpackage.gdb", false, cl)` 实测拿不到（真机日志
        //   `gdb model class not found`）。改成**按签名**找：
        //   `show` 只有一个两参数重载，第一个参数是图层模型对象。
        val m = cls.declaredMethods.firstOrNull {
            it.name == "show" && it.parameterCount == 2 &&
                it.parameterTypes[0] != String::class.java
        }
        if (m == null) {
            HookRegistry.register(F, SITE, SIG_LAYER, false, false, "method not found: show(gdb,Map)")
            Logger.w(TAG, "pendant: layer show() not found")
            return
        }
        Logger.i(TAG, "pendant: layer entry=" + m.parameterTypes.joinToString(",") { it.name })

        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_LAYER))
                .intercept { chain ->
                    val model = chain.getArg(0)
                    val v = chain.thisObject as? android.view.View
                    val n = layerShowProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.i(
                            TAG,
                            "pendant: layerShow #" + n + " cls=" +
                                (chain.thisObject?.javaClass?.name ?: "null") +
                                " size=" + (v?.width ?: -1) + "x" + (v?.height ?: -1),
                        )
                    }
                    if (model != null) {
                        runCatching { PendantRewrite.rewriteLayerModel(model) }
                            .onFailure { Logger.w(TAG, "pendant: layer rewrite failed ${it.javaClass.simpleName}") }
                        // ★★ 2026-12-07 **评论区挂件的正确入口**：
                        //   真机实证（13:43）评论区头像走 `LayerAvatarView#show(gdb,Map)`
                        //   （189×189），而 `onDraw` 里读 `avatar` 字段经常是 null
                        //   （`show` 里先赋值、`loadAvatarItem` 是协程异步），
                        //   所以 `isMyAvatar` 在那里恒 false。
                        //   这里**在 show 的当下**就判 mid 并登记，onDraw 直接查登记表。
                        runCatching { registerIfMine(model) }
                        // ★ 诊断：show 命中证据落文件（Logger 会脱敏/去重）。
                        runCatching {
                            if (showProbe < 60) {
                                showProbe++
                                val mid = runCatching {
                                    model.javaClass.declaredFields.firstOrNull {
                                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                            it.type == java.lang.Long.TYPE
                                    }?.also { it.isAccessible = true }?.getLong(model)
                                }.getOrNull() ?: 0L
                                probeFile(
                                    "show.txt",
                                    "show #" + showProbe + " mid=" + mid +
                                        " self=" + SelfMid.get() + "\n",
                                )
                            }
                        }
                    }
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_LAYER, true, ok,
            if (ok) "armed on $LAYER_VIEW#show(gdb,Map)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: layer armed=" + ok)

        // ★ 2026-12-07：真正生效的入口。`show()` 钩只保留诊断（统计模型里有几个挂件图层），
        //   换图本身改由 `onDraw` 叠画完成（见 [installLayerDraw]）。
        installLayerDraw(xp, cls)
    }


    /**
     * **挂件叠画入口**（2026-12-07 结论，替代走不通的「改图层模型」）。
     *
     * 钩 `LayerAvatarView#onDraw(Canvas)`，拦截器里先 `chain.proceed()` 让宿主按图层模型
     * 画完头像，再把我们的挂件位图按挂件图层（或整视图）等比缩放、居中叠画在最上层。
     *
     * 为什么这样最稳：9.21 的挂件图层资源字段 `bo8.a`（`fst0`）是空占位，官方模型里没有
     * URL 可改；`defpackage.k0x2` 的 Class 在 LSPosed 下模块 ClassLoader 看不到。叠画
     * 完全不碰模型类与 ClassLoader，只依赖一个公开的 `onDraw(Canvas)` 方法签名。
     */
    private fun installLayerDraw(xp: IHookBridge, cls: Class<*>) {
        val m = cls.declaredMethods.firstOrNull {
            it.name == "onDraw" && it.parameterCount == 1 &&
                it.parameterTypes[0] == android.graphics.Canvas::class.java
        }
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG_LAYER_DRAW, false, false, "method not found: onDraw(Canvas)",
            )
            Logger.w(TAG, "pendant: layer onDraw() not found")
            return
        }
        runCatching { m.isAccessible = true }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_LAYER_DRAW))
                .intercept { chain ->
                    val view = chain.thisObject!! as? android.view.View
                    // ★★★ 2026-12-07 **严重 bug 修复**：叠画原来对所有头像生效 ——
                    //   动态流/评论区的**别人**头像也被画上了我的挂件。
                    //   `LayerAvatarView#avatar`（`gdb`）的 `a` 字段就是 mid，
                    //   只有等于当前登录用户才处理；别人的头像原样放行、绝不干预。
                    val mine = view != null && isMyAvatar(view)
                    val n = drawHookProbe.incrementAndGet()
                    if (n <= 40) {
                        // ★ 2026-12-07：`Logger` 会去重/脱敏，诊断走原生 Log。
                        Logger.d("ui", "onDraw #" + n + " mine=" + mine +
                                " cls=" + (view?.javaClass?.name ?: "null") +
                                " size=" + (view?.width ?: -1) + "x" + (view?.height ?: -1),
                        )
                    }
                    if (!mine) {
                        // 别人的头像：原样放行，一个像素都不动（不抑制、不叠画）。
                        return@intercept chain.proceed()
                    }
                    // ★ 先抑制宿主自己的挂件层：宿主 `onDraw` 会按图层模型把官方挂件画出来，
                    //   不压掉的话原框会和我们的叠画叠在一起（用户看到的就是「原框还在」）。
                    //   把挂件层的可见标志 `f21545c` 置 false，宿主就跳过该层，只留我们的叠画。
                    runCatching { suppressPendantLayers(view) }
                        .onFailure { Logger.w(TAG, "pendant: suppress failed ${it.javaClass.simpleName}") }
                    // 再让宿主画完头像与其余图层，最后叠我们的挂件。
                    chain.proceed()
                    runCatching {
                        val canvas = chain.getArg(0) as? android.graphics.Canvas ?: return@runCatching
                        drawPendantOverlay(view, canvas)
                    }.onFailure {
                        Logger.w(TAG, "pendant: layer overlay failed ${it.javaClass.simpleName}")
                    }
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_LAYER_DRAW, true, ok,
            if (ok) "armed on $LAYER_VIEW#onDraw(Canvas)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: layer draw armed=" + ok)
    }


    /**
     * 这个 `LayerAvatarView` 显示的是**不是自己的头像**。
     *
     * `LayerAvatarView#avatar` 是 `gdb`，其 `a` 字段为 mid（`public final long a`）。
     * 读不到就当作「不是自己的」，宁可不画也不要把挂件糊到别人头像上。
     *
     * ★ 2026-12-07：读不到时**落文件诊断** —— 日志会被脱敏（含 mid 长数字），
     *   必须看文件才知道 `gdb` 到底有没有、`a` 读到了什么。
     */
    private fun isMyAvatar(view: android.view.View): Boolean {
        val self = SelfMid.get()
        // ★★ 2026-12-14 性能：这里在 `onDraw` 里**每帧每个头像**都会跑，原来是：
        //   ① 每次 `declaredFields.firstOrNull{...}` 全量扫字段（两个类 × 每帧）；
        //   ② 把结果拼成字符串 `"mid=123 field=x self=456"`；
        //   ③ 再用 `Regex.find` **正则解析回来**取 mid；
        //   ④ 每条都 `Log.e` + `probeFile` 同步写盘。
        //   真机热点：`LayerAvatarView#onDraw` 我们自己 26.6ms/次。
        //   现在：Field 按 Class 缓存一次；直接读 long 比较，不做字符串往返、不写盘。
        val model = avatarModelGetter.apply(view) ?: return false
        if (allowOverlay.contains(model)) return true
        val midGetter = longFieldGetter.apply(model) ?: return false
        val mid = runCatching { midGetter.getLong(model) }.getOrNull() ?: return false
        if (self.isBlank()) return false
        return runCatching { mid == self.toLong() }.getOrDefault(false)
    }


    /** `LayerAvatarView` / `gdb` 的字段访问按 Class 缓存（WeakHashMap 不阻止类卸载）。 */
    private val modelFieldCache =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Class<*>, java.lang.reflect.Field?>(),
        )


    private val longFieldCache =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Class<*>, java.lang.reflect.Field?>(),
        )


    /** 取 `LayerAvatarView#avatar`（`gdb`）模型对象。 */
    private val avatarModelGetter = object : java.util.function.Function<android.view.View, Any?> {
        override fun apply(view: android.view.View): Any? {
            val cls = view.javaClass
            val f = if (modelFieldCache.containsKey(cls)) {
                modelFieldCache[cls]
            } else {
                val found = cls.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        (it.type.simpleName == "gdc" || it.type.simpleName == "ecc" || it.type.simpleName == "tmb" || it.type.simpleName == "gdb")
                }?.also { runCatching { it.isAccessible = true } }
                modelFieldCache[cls] = found
                found
            } ?: return null
            return runCatching { f.get(view) }.getOrNull()
        }
    }


    /** 取模型里的 mid（第一个 `long` 字段）。 */
    private val longFieldGetter = object : java.util.function.Function<Any, java.lang.reflect.Field?> {
        override fun apply(model: Any): java.lang.reflect.Field? {
            val cls = model.javaClass
            if (longFieldCache.containsKey(cls)) return longFieldCache[cls]
            val found = cls.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE
            }?.also { runCatching { it.isAccessible = true } }
            longFieldCache[cls] = found
            return found
        }
    }


    /** `LayerAvatarView#show` 命中计数（诊断评论区用）。 */
    private val layerShowProbe = AtomicInteger(0)


    /** `onDraw` 命中计数（诊断：确认评论/动态页的 LayerAvatarView 是否走到这里）。 */
    private val drawHookProbe = AtomicInteger(0)


    /**
     * **叠画挂件**（[installLayerDraw] 的拦截器调用）。
     *
     * 宿主在 `onDraw` 里已按图层模型画完头像与各插件，这里把配置的挂件图
     * （`roam.pendant_url`）等比缩放、居中叠画在最上层。
     *
     * 动图优先：先取 [pendantDrawables]（`ImageDecoder` 解出的 `AnimatedImageDrawable`），
     * 画出来能播动效；没有（或 API < 28）再回落到 [pendantBitmaps] 的静帧。
     *
     * 目标矩形优先取**挂件图层**（`rv01` 带 `PENDENT_LAYER` 标签）在视图里的实际绘制区
     * （`a.k`，由 `rv01.f76410c` 按 normalSize 缩放得到）；找不到或为空时回落到整个视图，
     * 保证任何情况下都能画上去。
     */
    private fun drawPendantOverlay(view: android.view.View, canvas: android.graphics.Canvas) {
        // ★★ 2026-12-14 第三轮（真机 A/B 实测）：挂件开着时首页滚动掉帧 **49.6%**，
        //   关掉同一套操作只有 **15.5%** —— 34 个百分点是这个叠画吃掉的。
        //   原因不是逻辑，是**每帧在 308×308 的头像上绘制一张 1.35MB 的动图**：
        //   `AnimatedImageDrawable` 自带 ValueAnimator，每帧 invalidate 一次，
        //   每次 draw 都在做「大图 → 小框」的采样缩放（~400µs/次）。
        //   三处改动：① 解码时就 setTargetSize 到视图尺寸（draw 变成接近 1:1 拷贝）；
        //   ② 挂件 URL / 开关按 `Prefs.generation` 缓存（原来每帧读 3 个 SP 键）；
        //   ③ 诊断计数器只在 profiling 时自增。
        val profiling = com.bilipnp.app.zygisk.ArtHookBridge.profiling
        val probe = if (profiling) drawProbe.incrementAndGet() else 0
        if (!pendantState()) {
            if (probe in 1..3) Logger.i(TAG, "pendant: overlay skip enabled=false")
            return
        }
        val url = stateUrl
        if (!url.startsWith("http")) return

        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        val target = pendantLayerRect(view) ?: android.graphics.Rect(0, 0, w, h)

        // 动图优先：Drawable 画出来能播动效。
        val d = pendantDrawables[url]
        if (d != null) {
            // ★ 2026-12-16 性能第四轮：非 profiling 时 probe 恒为 0，旧的 `probe <= 3`
            //   恒真 —— 挂件动画每帧 invalidate，这里就每帧打一条日志（真机 logcat 实测
            //   每 50ms 一条 `overlay draw(anim) probe=0`），Logger 每条还要做 6 次正则 +
            //   时间格式化 + logd 写入，全在主线程。改成只在 profiling 的前几次打。
            if (probe in 1..3) Logger.i(TAG, "pendant: overlay draw(anim) probe=" + probe)
            val f = fitRect(d, target)
            d.bounds = android.graphics.Rect(
                f.left.toInt(), f.top.toInt(), f.right.toInt(), f.bottom.toInt(),
            )
            d.draw(canvas)
            return
        }
        // 回落静帧。
        val bmp = pendantBitmaps[url]
        if (bmp != null) {
            if (probe in 1..5 || (probe > 0 && probe % 500 == 0)) {
                Logger.i(
                    TAG,
                    "pendant: overlay draw probe=" + probe + " view=" + w + "x" + h +
                        " target=" + target.width() + "x" + target.height() +
                        " bmp=" + bmp.width + "x" + bmp.height,
                )
            }
            canvas.drawBitmap(bmp, null, fitRect(bmp, target), pendantPaint)
            return
        }
        // 还没下下来：触发异步下载，本帧不画（下完会 post invalidate 重绘）。
        if (probe in 1..3) Logger.i(TAG, "pendant: overlay trigger load")
        waiters.add(view)
        triggerPendantLoad(url, view)
    }


    /**
     * 等这个挂件位图的视图集合。
     *
     * **根因**：
     *   动态流里头像视图是**回收复用**的，`onDraw` 只在那一次绑定后被调几次；
     *   位图下载完（几百毫秒）时，发起请求的那个 View 实例早就被回收/换绑了，
     *   `view.post { invalidate() }` 落在一个不再绘制的实例上 ⇒ 永远画不出来。
     *   改成记下所有等过这张图的视图，下载完成后**逐个** invalidate。
     */
    private val waiters = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<android.view.View, Boolean>(),
    )


    /** 下载完成后唤醒所有等图的视图。 */
    private fun wakeWaiters() {
        val list = ArrayList(waiters)
        waiters.clear()
        for (v in list) {
            runCatching { v.post { v.invalidate() } }
        }
    }


    /** 叠画调用计数（诊断用：确认 `onDraw` 钩子在动态/评论页也被调到）。 */
    private val drawProbe = AtomicInteger(0)


    // 挂件状态缓存（按配置代次失效；避免每帧读 3 个 SharedPreferences 键）----
    @Volatile private var stateGen: Long = Long.MIN_VALUE

    /** LSPosed 模式下 generation 不可靠（配置写入不经过 Prefs.write），用 1 秒 TTL 兜底。 */
    @Volatile private var stateCachedAt: Long = 0L



    /** 当前挂件图 URL（规范化后）；只有 [pendantState] 返回 true 时才有意义。 */
    @Volatile private var stateUrl: String = ""
    @Volatile private var stateEnabled: Boolean = false


    /** 挂件是否可以叠画（等价于 [enabled]），但命中缓存时不碰 SharedPreferences。 */
    private fun pendantState(): Boolean {
        val g = Prefs.generation
        // ⚠️ 同 GarbHookFeature：代次缓存只在 Zygisk 模式启用（LSPosed 的配置写入
        //   不经过 Prefs.write，代次不会变，靠它会「改了开关不刷新」）。
        if (com.bilipnp.app.zygisk.RuntimeEnv.active && g == stateGen) return stateEnabled
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - stateCachedAt < 1000L) return stateEnabled
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        val on = u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
        stateUrl = u
        stateEnabled = on
        stateGen = g
        stateCachedAt = now
        return on
    }

    /**
     * **抑制宿主自己的挂件层**，避免原框和我们的叠画叠在一起。
     *
     * 宿主 `LayerAvatarView#onDraw` 按图层模型绘制，挂件层的可见标志是
     * `com.bilibili.lib.avatar.layers.a#f21545c`（`onDraw` 里 `if (... aVar.f21545c ...)`
     * 才画）。把它置 false，宿主就跳过该层，只留我们的叠画。
     *
     * 图层对象分布在三处：`layers`（ArrayList&lt;a&gt;，groups 的扁平化）、
     * `groups`（ArrayList&lt;rdb&gt;，每个 rdb 有 `f75305c` = List&lt;a&gt;）、
     * `fallbackGroup`（单个 rdb）。这里把三处都扫到，逐个找标签含 `PENDENT_LAYER`
     * `a`，置其 `f21545c = false`。
     */

    /**
     * 每个 LayerAvatarView 只做一次反射搜索，结果缓存在这里。
     *
     * ★ 2026-12-14 性能事故：`onDraw` 每帧都调，而 [suppressPendantLayers] 原来
     *   **每次都要**遍历视图的全部声明字段、再对每个对象递归遍历它的 List 字段
     *   （纯反射 + HashSet 分配）。真机热点统计：`LayerAvatarView#onDraw`
     *   **我们自己 26.6ms/次**，一帧都画不完。
     *   视图的层结构与 Field 引用是稳定的，缓存成 `(layer, 可见标志 Field)` 后
     *   每帧只剩几次 `setBoolean`。
     */
    private val layerCache =
        java.util.WeakHashMap<android.view.View, List<Pair<Any, java.lang.reflect.Field>>>()


    /**
     * ★ 2027-01-02 9.26「我的页原头像框还在」根因修复。
     *
     * 9.26 的 `LayerAvatarView#show(gdc, Map)` 每次进入/刷新我的页都会被调多次（日志实测 3 次），
     * 每次 `buildLayers()` 都会 `cleanLayers()` 清空 `layers` 再**新建**一批 `com.bilibili.lib.avatar.layers.a`
     * 对象。而 [layerCache] / [layerRectCache] 是按 View 缓存「layer 对象 → 字段」的：
     * 第一次 onDraw 扫到的是旧一批 layer，之后宿主重建图层，缓存里的 layer 对象已经不在视图里了，
     * 于是 [suppressPendantLayers] 把旧对象的可见标志置 false 对当前图层毫无作用 ⇒
     * 宿主自己的官方挂件层照画，用户看到「原头像框还在」。
     *
     * 这里用 `LayerAvatarView#layers`（9.21/9.26 字段名都是 layers）首元素的**对象身份**当签名：
     * 每次 onDraw 先读一次列表（一次 Field.get），首元素变了就说明图层被重建 → 两份缓存都失效重扫。
     * 只在对象身份变化时重扫，平时每帧仍只是一次 Field.get + 引用比较，不回到 2026-12-14 的反射热路径。
     */
    private val layerListFieldCache =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Class<*>, java.lang.reflect.Field?>(),
        )

    private val layerSig =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<android.view.View, Any?>(),
        )

    /** 取视图当前 `layers` 列表（按 Class 缓存 Field；读不到返回 null，调用方不失效缓存）。 */
    private fun layerListOf(view: android.view.View): List<*>? {
        val cls = view.javaClass
        val f = if (layerListFieldCache.containsKey(cls)) {
            layerListFieldCache[cls]
        } else {
            val found = cls.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.name == "layers" && List::class.java.isAssignableFrom(it.type)
            }?.also { runCatching { it.isAccessible = true } }
            layerListFieldCache[cls] = found
            found
        } ?: return null
        return runCatching { f.get(view) as? List<*> }.getOrNull()
    }

    /** 视图的图层列表被宿主重建过（首元素身份变了）→ 让按 View 缓存的两份扫描结果失效。 */
    private fun invalidateLayerCacheIfRebuilt(view: android.view.View) {
        val list = layerListOf(view) ?: return
        val sig = list.firstOrNull()
        val old = synchronized(layerSig) { layerSig[view] }
        if (old !== sig) {
            synchronized(layerSig) { layerSig[view] = sig }
            synchronized(layerCache) { layerCache.remove(view) }
            synchronized(layerRectCache) { layerRectCache.remove(view) }
        }
    }


    private fun suppressPendantLayers(view: android.view.View) {
        invalidateLayerCacheIfRebuilt(view)
        var cached = synchronized(layerCache) { layerCache[view] }
        if (cached == null) {
            cached = scanPendantLayers(view)
            synchronized(layerCache) { layerCache[view] = cached }
        }
        for ((layer, visField) in cached) {
            runCatching { visField.setBoolean(layer, false) }
        }
    }


    /** 一次性反射搜索：找出「挂件层对象 + 它的可见标志 Field」。 */
    private fun scanPendantLayers(
        view: android.view.View,
    ): List<Pair<Any, java.lang.reflect.Field>> {
        val out = ArrayList<Pair<Any, java.lang.reflect.Field>>(4)
        runCatching {
            val seen = java.util.HashSet<Any?>()
            val queue = ArrayDeque<Any?>()
            // 视图的所有字段值都入队（List 与单个对象都收）。
            for (f in view.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                runCatching { f.isAccessible = true }
                val v = runCatching { f.get(view) }.getOrNull() ?: continue
                queue.addLast(v)
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (cur == null || !seen.add(cur)) continue
                if (cur is List<*>) {
                    for (item in cur) queue.addLast(item)
                    continue
                }
                // 对象：把它的 List 字段入队（`rdb.f75305c` 这种）。
                for (g in cur.javaClass.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(g.modifiers)) continue
                    if (!List::class.java.isAssignableFrom(g.type)) continue
                    runCatching { g.isAccessible = true }
                    val list = runCatching { g.get(cur) as? List<*> }.getOrNull() ?: continue
                    queue.addLast(list)
                }
            }
            // 队列里剩下的对象里，找带 `rv01` 的（就是 `a` 图层对象）。
            for (layer in seen) {
                if (layer == null) continue
                val rvField = layer.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        (it.type.simpleName == "p431" || it.type.simpleName == "uv21" || it.type.simpleName == "kv11" || it.type.simpleName == "rv01")
                }?.also { it.isAccessible = true } ?: continue
                val rv = rvField.get(layer) ?: continue
                if (!PendantRewrite.layerIsPendant(rv)) continue
                // 可见标志：先按 9.21 的明文名 `f21545c`，再按「boolean 类型」兜底。
                val visField = layer.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        it.type == java.lang.Boolean.TYPE && it.name == "f21545c"
                }?.also { it.isAccessible = true }
                    ?: layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            it.type == java.lang.Boolean.TYPE
                    }?.also { it.isAccessible = true }
                    ?: continue
                runCatching { out.add(layer to visField) }
            }
        }
        return out
    }

    /**
     * 找到视图里**挂件图层**的实际绘制矩形（`com.bilibili.lib.avatar.layers.a#k`）。
     *
     * `LayerAvatarView` 的 `layers` 是 `ArrayList<a>`，每个 `a` 持有 `rv01`（图层数据）
     * 与 `k`（已按 normalSize 缩放好的绘制矩形）。遍历找出标签含 `PENDENT_LAYER` 的那个，
     * 返回它的 `k`；找不到或矩形为空则返回 null（由调用方回落到整视图）。
     */

    /**
     * ★ 2026-12-16 性能第四轮：反射结果按 View 缓存，不再每帧重扫。
     *
     * 旧实现每次 `onDraw` 都要 `view.javaClass.declaredFields`（每次拷贝新数组）+ 遍历
     * 每个 List 字段 + 对每个 layer 再 `declaredFields.firstOrNull{ rv01 }` + 找 Rect 字段。
     * 挂件动画每帧 invalidate，这条反射链就每帧每头像跑一遍 —— 这是真机 `LayerAvatarView#onDraw`
     * 热点里除绘制外的第二大开销。层结构与 Field 引用稳定（同 [layerCache] 的前提），
     * 缓存成 `(layer 对象, Rect 字段)`，每帧只剩一次 `field.get(layer)`。
     */
    private val layerRectCache =
        java.util.WeakHashMap<android.view.View, List<Pair<Any, java.lang.reflect.Field>>>()


    private fun pendantLayerRect(view: android.view.View): android.graphics.Rect? {
        invalidateLayerCacheIfRebuilt(view)
        var cached = synchronized(layerRectCache) { layerRectCache[view] }
        if (cached == null) {
            cached = scanPendantRectLayers(view)
            synchronized(layerRectCache) { layerRectCache[view] = cached }
        }
        for ((layer, field) in cached) {
            val rect = runCatching { field.get(layer) as? android.graphics.Rect }.getOrNull() ?: continue
            if (rect.width() > 0 && rect.height() > 0) return rect
        }
        // 缓存的层对象失效（视图重绑后换了一批）→ 重扫一次并更新缓存。
        val fresh = scanPendantRectLayers(view)
        if (fresh.isNotEmpty()) synchronized(layerRectCache) { layerRectCache[view] = fresh }
        for ((layer, field) in fresh) {
            val rect = runCatching { field.get(layer) as? android.graphics.Rect }.getOrNull() ?: continue
            if (rect.width() > 0 && rect.height() > 0) return rect
        }
        return null
    }


    /** 一次性反射搜索：找出「挂件层对象 + 它的绘制矩形 Field」。 */
    private fun scanPendantRectLayers(
        view: android.view.View,
    ): List<Pair<Any, java.lang.reflect.Field>> {
        val out = ArrayList<Pair<Any, java.lang.reflect.Field>>(2)
        runCatching {
            // ★ 注意：`LayerAvatarView` 里 `groups`（ArrayList<rdb>）声明在 `layers`
            //   （ArrayList<a>）之前，不能只取第一个 List 字段 —— 那会拿到 `groups`，
            //   其元素 `rdb` 没有 `rv01` 字段，永远找不到挂件层。这里遍历**所有** List
            //   字段，逐个看元素里有没有 `rv01`，命中挂件层的那个才用。
            for (f in view.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (!List::class.java.isAssignableFrom(f.type)) continue
                runCatching { f.isAccessible = true }
                val layers = runCatching { f.get(view) as? List<*> }.getOrNull() ?: continue
                for (layer in layers) {
                    if (layer == null) continue
                    val rvField = layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            (it.type.simpleName == "p431" || it.type.simpleName == "uv21" || it.type.simpleName == "kv11" || it.type.simpleName == "rv01")
                    }?.also { it.isAccessible = true } ?: continue
                    val rv = rvField.get(layer) ?: continue
                    if (!PendantRewrite.layerIsPendant(rv)) continue
                    val rectField = layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            it.type == android.graphics.Rect::class.java
                    }?.also { it.isAccessible = true } ?: continue
                    out.add(layer to rectField)
                }
            }
        }
        return out
    }


    /** 把位图**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(bmp: android.graphics.Bitmap, target: android.graphics.Rect): android.graphics.RectF =
        fitRect(bmp.width, bmp.height, target)


    /** 把 Drawable**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(
        d: android.graphics.drawable.Drawable,
        target: android.graphics.Rect,
    ): android.graphics.RectF =
        fitRect(d.intrinsicWidth, d.intrinsicHeight, target)


    /** 按源宽高**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(sw: Int, sh: Int, target: android.graphics.Rect): android.graphics.RectF {
        val bw = sw.toFloat()
        val bh = sh.toFloat()
        val tw = target.width().toFloat()
        val th = target.height().toFloat()
        val scale = if (bw > 0f && bh > 0f) minOf(tw / bw, th / bh) else 1f
        val dw = bw * scale
        val dh = bh * scale
        val left = target.left + (tw - dw) / 2f
        val top = target.top + (th - dh) / 2f
        return android.graphics.RectF(left, top, left + dw, top + dh)
    }


    /**
     * 异步下载挂件素材并缓存，下完 `post { invalidate() }` 触发重绘。
     *
     * 用 `putIfAbsent` 去重：`onDraw` 每帧都可能触发，同一 URL 只下一次。
     * 请求头带 UA + Referer，与「保存到相册」同一套 —— 裸 `openStream()` 会被图床拒。
     *
     * **先下原始字节**，再解码：API 28+ 用 `ImageDecoder.decodeDrawable` 解动图
     * （`AnimatedImageDrawable`，能播动效）；解不出来或 API < 28 再回落 `BitmapFactory` 静帧。
     */
    private fun triggerPendantLoad(url: String, view: android.view.View) {
        // `putIfAbsent` 返回旧值（非 null）说明已在下载中，直接返回；返回 null 说明本帧抢到下载权。
        if (pendantLoading.putIfAbsent(url, true) != null) return
        Thread {
            val bytes = runCatching {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            pendantLoading.remove(url)
            if (bytes == null || bytes.isEmpty()) {
                Logger.w(TAG, "pendant: layer load failed url=" + url.take(80))
                return@Thread
            }

            // 动图优先：ImageDecoder 解 Drawable（API 28+）。
            // ★ 2026-12-14：按**视图尺寸**解码（setTargetSize），别把 1000px 的动图
            //   每帧在 308px 的头像上采样缩放 —— 那是 400µs/帧的来源。
            val side = maxOf(view.width, view.height).let {
                if (it > 0) it.coerceIn(64, 768) else 320
            }
            val drawable = decodeDrawable(bytes, side)
            if (drawable != null) {
                pendantDrawables[url] = drawable
                startAnimated(drawable, view)
                Logger.i(TAG, "pendant: layer loaded(anim) " + bytes.size + "B side=" + side)
                wakeWaiters()
                return@Thread
            }

            // 回落静帧。
            val bmp = runCatching {
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                pendantBitmaps[url] = bmp
                Logger.i(TAG, "pendant: layer loaded(still) " + bmp.width + "x" + bmp.height)
                wakeWaiters()
            } else {
                Logger.w(TAG, "pendant: layer decode failed url=" + url.take(80))
            }
        }.apply {
            isDaemon = true
            name = "roam-pendant-load"
        }.start()
    }


    /**
     * API 28+ 用 `ImageDecoder` 把字节解成 Drawable。
     *
     * 动图 WebP/GIF/APNG 会解出 `AnimatedImageDrawable`（能播动效），静态图解出普通 Drawable。
     * API < 28 或解失败返回 null，由调用方回落 `BitmapFactory` 静帧。
     */
    private fun decodeDrawable(
        bytes: ByteArray,
        sidePx: Int = 0,
    ): android.graphics.drawable.Drawable? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        // `ImageDecoder.Source` 的 stub 不暴露 `close()`，且字节数组源是短生命周期，
        // 解码完即由 GC 回收，这里直接解码不显式关闭。
        return runCatching {
            android.graphics.ImageDecoder.decodeDrawable(
                android.graphics.ImageDecoder.createSource(bytes),
            ) { decoder, info, _ ->
                // ★ 2026-12-14：解码期缩放。动图每帧都要绘制，原图（常见 1000px+）
                //   在 308px 头像上做 bilinear 采样，单次 draw 实测约 400µs；
                //   缩到目标尺寸后每帧接近 1:1 拷贝。内存也按平方级下降。
                if (sidePx > 0) {
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > sidePx) {
                        val scale = sidePx.toFloat() / longest
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        }.getOrNull()
    }


    /**
     * 启动动图并挂上回调，让视图每帧重绘以推进动画。
     *
     * `AnimatedImageDrawable` 内部用 `ValueAnimator` 驱动，每帧调 `invalidateSelf()`，
     * 经 [android.graphics.drawable.Drawable.Callback] 转成 `view.postInvalidateOnAnimation()`，
     * 视图才会持续重绘、动画才走得动。
     */
    private fun startAnimated(d: android.graphics.drawable.Drawable, view: android.view.View) {
        if (d !is android.graphics.drawable.Animatable) return
        runCatching { d.start() }
        d.callback = object : android.graphics.drawable.Drawable.Callback {
            override fun invalidateDrawable(drawable: android.graphics.drawable.Drawable) {
                view.postInvalidateOnAnimation()
            }

            override fun scheduleDrawable(
                drawable: android.graphics.drawable.Drawable,
                who: Runnable,
                what: Long,
            ) {
                view.postDelayed(who, what)
            }

            override fun unscheduleDrawable(
                drawable: android.graphics.drawable.Drawable,
                who: Runnable,
            ) {
                view.removeCallbacks(who)
            }
        }
    }


    // ---- 模型改写/诊断簇（2026-12-31 拆分：实现在 [PendantRewrite]） ----
    internal fun rewrite(param: Any) = PendantRewrite.rewrite(param)
    internal fun isAvatarUrl(v: String): Boolean = PendantRewrite.isAvatarUrl(v)


}
