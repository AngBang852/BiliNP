package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.SystemClock
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.HostSignature
import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.JsonHookFeature
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File

/**
 * 自定义底栏：按配置过滤首页底部导航里的项，并把当前候选交给设置页多选。
 *
 * ## 钩点选择（2026-10-19 定稿：与上游 BiliRoaming 同一条路）
 *
 * **生效面 = `com.alibaba.fastjson.JSON.parseObject` 的解析出口**（site130）。
 * 判 `result.getClass() == MainResourceManager$TabResponse` 后改
 * `tabData.bottom`（删隐藏项 + `roam.drawer` 的「我的」项），再原对象返回。
 *
 * 这条路同时覆盖：
 * - 网络首次拿到 tab 响应（宿主自己 `JSON.parseObject` 出来）；
 * - **冷启动从磁盘缓存恢复**（`a#j()` 读 `files/home_tab_v2.data` 后同样走 `parseObject`）。
 *
 * 上游同源取证：`jadx-biliroaming\sources\biliroaming\C0155h0.java:2407-2435` 用字符串锚点
 * `"toJSON error"` 定位 `JSON` 类、按 `"parseObject"` 取方法；回调在 `C0012ab.java:104-118`
 * 判 `result.getClass() == TabResponse` 后 `getObjectField("tabData") → "bottom" → removeIf`。
 *
 * ★ 之前两版钩点为什么都不对（都保留在注释里，避免下次再走回头路）：
 * 1. `resource.a#k(TabResponse)`（site43）：它只管「把 JSON 写进 home_tab_v2.data 并上报」，
 *    而且 `MainResourceManager.S()` 是**先**转换列表、**后**调它；真机上它在本机冷启动时根本不跑
 *    （候选长期为空就是这么来的）。现在只留作**候选捕获**用。
 * 2. `MainResourceManager#w` / `#I`（旧 site128/129）：逻辑上更精准（唯一的 Tab→页面项 转换器），
 *    但真机实测 `armed=true` 却一次都不命中 —— 那两条装配路在 7.4.0 本机没被走。已删除，
 *    免得留下「看起来有钩子、其实不生效」的假象。
 */
internal object BottomBarFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 43

    /** 候选捕获（`a#k`，网络响应到达时）。 */
    internal const val SITE_CAPTURE = 43

    /** 生效面（fastjson 解析出口）。 */
    internal const val SITE_JSON = 130

    /** 过滤点之二（`MainResourceManager#w` 转换器）。 */
    internal const val SITE_CONVERT = 128

    /** 解析类按锚点定位（DexKit，后台线程）。 */
    internal const val SITE_JSON_ANCHOR = 131

    /** 早期探针（`onPackageLoaded`，早于宿主任何应用代码）：只留痕，不做任何行为。 */
    internal const val SITE_EARLY = 132
    internal const val SIG = BottomBarPolicy.SIG

    /** 宿主 tab 缓存读一次后缓存进内存的时长：菜单一次换页会构建几十行，避免反复读盘。 */
    private const val DISK_MEMO_MS = 10_000L

    /** 装配时拿到的宿主 Context（读 `home_tab_v2.data` 用；菜单侧调用也会带 ctx，两者等价）。 */
    @Volatile
    private var appContext: Context? = null

    /** 运行期见过的底栏项（菜单侧候选来源之一；只在内存里，不落盘）。 */
    @Volatile
    private var captured: List<BottomBarPolicy.BottomEntry> = emptyList()

    /** 从宿主 tab 缓存文件读到的候选（带 [diskMemoAt]，见 [DISK_MEMO_MS]）。 */
    @Volatile
    private var diskMemo: List<BottomBarPolicy.BottomEntry> = emptyList()

    @Volatile
    private var diskMemoAt = 0L

    /** 一次性诊断：把宿主 filesDir 的文件名列出来，找「我的页」菜单配置缓存。 */
    @Volatile private var listedFiles = false

    /** 早装（onPackageLoaded）是否已把捕获 + 解析出口过滤装上。 */
    private val earlyArmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 早装版的配置/签名闸门是否已打开（见 [ensureGate]）。 */
    @Volatile
    private var gatePass = false

    /** 早装阶段拿到的 Application Context（ContentProvider 阶段）。 */
    @Volatile
    private var earlyCtx: Context? = null

    /** 顶部标签清单是否已留痕（一次性日志，用于核对未登记的入口名/uri）。 */
    @Volatile
    private var topTabsLogged = false
    /** [filterBottom] 首次执行是否已留痕（一次性证据日志）。 */
    @Volatile
    private var convertLogged = false

    /** 「净化红点」首次生效时是否已打印 tab 字段表（一次性诊断）。 */
    private val redDotDump = java.util.concurrent.atomic.AtomicBoolean(false)


    /** 「移动我的页面到侧边栏」原始开关（上游键 `drawer`）。 */
    internal fun drawerRaw(): Boolean = Prefs.bool(Prefs.K_ROAM_DRAWER)

    /**
     * 生效值：上游 `C0012ab.java:115` 的条件是 `drawer && !hidden`，
     * 即「启用隐藏功能」总闸打开时，抽屉项**不再**移除底栏的「我的」。
     */
    internal fun drawerOn(): Boolean {
        // ★ 2026-10-20 用户定案：「移动我的页面到侧边栏」整项删除，**键不再被消费**。
        // 7.4.0 主框架没有左侧抽屉（全包无 DrawerLayout/openDrawer，只有 bilibili://main/drawer/*
        // 这类条目地址），这个开关能做的只有「把底栏『我的』删掉」，等于把用户关在门外 —— 不做。
        // 保留 drawerRaw() 仅用于日志；老配置里若残留 true，也不会再动底栏。
        if (drawerRaw() && drawerLegacyLogged.compareAndSet(false, true)) {
            Logger.i("roam", "roam.drawer=true 已忽略（该项已删除，底栏不再移除「我的」）")
        }
        return false
    }

    private val drawerLegacyLogged = java.util.concurrent.atomic.AtomicBoolean(false)


    internal fun hiddenRaw(): String = Prefs.string(Prefs.K_ROAM_HIDE_BOTTOM_ITEMS)


    /**
     * 底栏候选（菜单多选用）：**运行期捕获 → 宿主 tab 缓存文件 → 空**。
     *
     * @param ctx 菜单行拿到的 Context（宿主进程里就是宿主 Activity）；为空时退回装配时记下的 Context。
     */
    internal fun candidates(ctx: Context? = null): List<BottomBarPolicy.BottomEntry> {
        captured.takeIf { it.isNotEmpty() }?.let {
            Logger.d("roam", "bottom candidates: source=capture n=${it.size}")
            return it
        }
        val c = ctx ?: appContext ?: return emptyList()
        if (com.bilipnp.app.BuildConfig.DEBUG && !listedFiles) {
            listedFiles = true
            runCatching {
                Logger.i("roam", "bottom filesDir=" + c.filesDir.list()?.joinToString(","))
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (diskMemo.isNotEmpty() && now - diskMemoAt < DISK_MEMO_MS) return diskMemo
        val fromDisk = readDiskCache(c)
        if (fromDisk.isNotEmpty()) {
            diskMemo = fromDisk
            diskMemoAt = now
        }
        return fromDisk
    }

    /**
     * 读宿主自己的 tab 缓存（[BottomBarPolicy.HOST_TAB_CACHE_FILE]，由 `a#k` 写、`a#j` 读）。
     *
     * 任何异常都只记日志并返回空：这一步是「让设置页能列候选」的兜底，不该反过来把菜单弄崩。
     */
    private fun readDiskCache(ctx: Context): List<BottomBarPolicy.BottomEntry> {
        val file = runCatching { File(ctx.filesDir, BottomBarPolicy.HOST_TAB_CACHE_FILE) }.getOrNull()
            ?: return emptyList()
        if (!file.isFile) {
            Logger.i("roam", "bottom candidates: source=disk MISSED (no ${BottomBarPolicy.HOST_TAB_CACHE_FILE})")
            return emptyList()
        }
        val len = file.length()
        if (len <= 0L || len > BottomBarPolicy.MAX_CACHE_BYTES) {
            Logger.w("roam", "bottom candidates: cache size rejected ($len bytes)")
            return emptyList()
        }
        val text = runCatching { file.readText() }.getOrElse {
            Logger.w("roam", "bottom candidates: cache read failed: ${it.javaClass.simpleName}")
            return emptyList()
        }
        // DEBUG：把宿主 tab 缓存复制到外部私有目录，供真机核对 extras/角标字段。
        if (com.bilipnp.app.BuildConfig.DEBUG) runCatching {
            val out = File(ctx.getExternalFilesDir(null), "bilipnp/tab_cache_debug.json")
            out.parentFile?.mkdirs()
            out.writeText(text)
        }
        val list = BottomBarPolicy.parseCandidates(text)
        // ageMin = 该文件多久没被宿主写过（宿主每次 tab 响应都会 delete+write）。用于判断
        // 「本机底栏到底还走不走这张表」：ageMin 恒变大 ⇒ `a#k` 早不跑了，这条路是历史残留。
        val ageMin = runCatching { (System.currentTimeMillis() - file.lastModified()) / 60_000L }.getOrDefault(-1L)
        if (list.isEmpty()) {
            // 文件在、候选却为 0：结构假设与宿主实际序列化结果不符时才走这里。
            Logger.w("roam", "bottom candidates: cache unparsed ageMin=$ageMin -> ${BottomBarPolicy.describeCache(text)}")
        } else {
            Logger.i("roam", "bottom candidates: source=disk n=${list.size} bytes=$len ageMin=$ageMin")
        }
        return list
    }

    internal fun summary(ctx: Context? = null): String =
        BottomBarPolicy.summary(hiddenRaw(), candidates(ctx), drawerOn())

    internal fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context? = null) {
        if (ctx != null) appContext = ctx
        if (!RoamFeature.enabled()) {
            HookRegistry.register(
                F, SITE_CAPTURE, SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off (gate)",
            )
            HookRegistry.register(
                F, SITE_JSON, BottomBarPolicy.JSON_SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off (gate)",
            )
            return
        }

        // ★ 2026-10-19：宿主可能有**不止一个** ClassLoader 持有这些类（双份类 / 插件化），
        // 装钩只认 `defaultClassLoader` 会漏掉真正在跑的那一份。这里把能拿到的 loader 都装一遍，
        // 并把「两份是不是同一个类对象」打进日志（不同 ⇒ 之前所有 armed 但零命中的钩子就说得通了）。
        val loaders = listOfNotNull(cl, ctx?.classLoader).distinct()
        val dup = loaders.size > 1 && runCatching {
            Class.forName(BottomBarPolicy.HOST_CONVERT_CLASS, false, loaders[0]) !==
                Class.forName(BottomBarPolicy.HOST_CONVERT_CLASS, false, loaders[1])
        }.getOrDefault(false)
        Logger.i(
            "roam",
            "classloader probe: loaders=${loaders.size} duplicateClasses=$dup" +
                " base=${loaders[0].javaClass.simpleName}" +
                (loaders.getOrNull(1)?.let { " ctx=${it.javaClass.simpleName}" } ?: ""),
        )
        for (loader in loaders) {
            // 早装已覆盖「捕获 + 解析出口」时不再重复装（双重钩子会让同一份数据被处理两次）。
            if (!earlyArmed.get()) {
                installCapture(xp, loader)
                installJsonFilter(xp, loader)
            }
            installConvertFilter(xp, loader)
        }
        // 预热候选：冷启动时读一次宿主 tab 缓存（后台线程，不碰主线程）。
        // 好处有两条：① 设置页第一次打开就有列表，不用等用户先去首页转一圈；
        // ② 缓存结构与预期不符时，启动日志里立刻能看到 describeCache 的结论。
        Thread({
            runCatching { candidates() }
                .onFailure { Logger.w("roam", "bottom warmup failed: ${it.javaClass.simpleName}") }

        }, "bilipnp-bottom").apply { isDaemon = true }.start()
        Logger.i("roam", HookRegistry.report())
    }

    /**
     * 候选捕获（site43）：`tv.danmaku.bili.ui.main2.resource.a#k(TabResponse)`。
     *
     * 只在网络 tab 响应到达时跑；**不再承担过滤职责**（过滤在 [installJsonFilter]）。
     * 保留它的唯一价值：给设置页一份「不经我们手改过」的完整候选。
     */
    private fun installCapture(xp: XposedInterface, cl: ClassLoader) {
        val hostClass = runCatching { Class.forName(BottomBarPolicy.HOST_HOOK_CLASS, false, cl) }.getOrNull()
        val method = hostClass?.declaredMethods?.firstOrNull {
            it.name == BottomBarPolicy.HOST_HOOK_METHOD && it.parameterCount == 1
        }
        if (hostClass == null || method == null) {
            HookRegistry.register(
                F, SITE_CAPTURE, SIG,
                resolved = false, armed = false,
                reason = "resource.a#k(TabResponse) not found",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_CAPTURE, "$SIG/l${System.identityHashCode(cl) % 1000}"))
                .intercept { chain ->
                    val result = chain.proceed()
                    val response = chain.args.getOrNull(0)
                    if (response != null) {
                        runCatching { capture(response) }
                            .onFailure { Logger.w("roam", "hide_bottom capture failed: ${it.javaClass.simpleName}: ${it.message}") }
                    }
                    result
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE_CAPTURE, SIG,
            resolved = true, armed = armed,
            reason = if (armed) "capture tabData.bottom for the settings dialog (no filtering here)"
            else "hook() rejected by framework",
        )
        Logger.i("roam", "hide_bottom capture armed=$armed site=$SITE_CAPTURE")
    }

    /**
     * ★★ 生效面（site130）：在宿主**真正用的那个** JSON 解析类的 `parseObject` 出口改对象。
     *
     * ## 为什么不能只按类名找 `com.alibaba.fastjson.JSON`
     *
     * 第一版这么做了：`Class.forName("com.alibaba.fastjson.JSON")` 找得到、9 个重载全部装上了
     * （`json armed=9/9`），但真机上**一次都不命中**，而宿主自己的 `CachedResourceResolver`
     * （`a#k`/`a#j` 的日志）也从未出现 —— 说明解析走的是**另一份** JSON 实现（混淆/多份 fastjson）。
     *
     * 上游 BiliRoaming 正是为此才不写死类名：版本表用字符串锚点 **`"toJSON error"`**
     * 在 dex 里定位 `JSON` 类，再按 `"parseObject"` 取方法
     * （`jadx-biliroaming\sources\biliroaming\C0155h0.java:2407-2435`）。
     * 这里照同一套：先按类名试（未混淆时就是它），再用 DexKit 锚点找真正的那个类并补钩。
     * DexKit 查询必须离开主线程（本项目纪律），所以走后台线程。
     */
    private fun installJsonFilter(xp: XposedInterface, cl: ClassLoader) {
        val responseCls = runCatching {
            Class.forName(BottomBarPolicy.HOST_TAB_RESPONSE_CLASS, false, cl)
        }.getOrNull()
        if (responseCls == null) {
            HookRegistry.register(
                F, SITE_JSON, BottomBarPolicy.JSON_SIG, resolved = false, armed = false,
                reason = "TabResponse class not found",
            )
            return
        }
        val named = runCatching {
            Class.forName(BottomBarPolicy.HOST_JSON_CLASS, false, cl)
        }.getOrNull()
        val armedNamed = if (named != null) hookParseObjectAll(xp, named, responseCls, "named") else 0
        Logger.i("roam", "hide_bottom json named-armed=$armedNamed site=$SITE_JSON")
        resolveJsonClassByAnchor(xp, cl, responseCls)
    }

    /** 锚点解析只做一次（装了多个 ClassLoader 时不重复跑 DexKit）。 */
    private val anchorStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 上游同款锚点定位：`"toJSON error"` → 声明类 → 该类上的 `parseObject` 全部重载补钩。
     * 解析成功后记一条日志（类名可读与否都照实打，便于后续版本核对）。
     */
    private fun resolveJsonClassByAnchor(xp: XposedInterface, cl: ClassLoader, responseCls: Class<*>) {
        if (!anchorStarted.compareAndSet(false, true)) return
        Thread({
            val anchor = BottomBarPolicy.JSON_CLASS_ANCHOR
            val method = runCatching {
                val bridge = DexWarmUp.bridgeOrNull() ?: return@runCatching null
                bridge.findMethod(
                    FindMethod.create().matcher(MethodMatcher.create().usingStrings(anchor)),
                ).firstOrNull()?.getMethodInstance(cl)
            }.getOrElse {
                Logger.w("roam", "hide_bottom anchor resolve failed: ${it.javaClass.simpleName}")
                null
            }
            val cls = method?.declaringClass
            if (cls == null) {
                HookRegistry.register(
                    F, SITE_JSON_ANCHOR, BottomBarPolicy.JSON_ANCHOR_SIG, resolved = false, armed = false,
                    reason = "dexkit found no method carrying \"$anchor\"",
                )
                Logger.w("roam", "hide_bottom anchor MISSED (\"$anchor\")")
                return@Thread
            }
            val armed = hookParseObjectAll(xp, cls, responseCls, "anchor")
            HookRegistry.register(
                F, SITE_JSON_ANCHOR, BottomBarPolicy.JSON_ANCHOR_SIG, resolved = true, armed = armed > 0,
                reason = if (armed > 0) "parse exit hooked via \"$anchor\" anchor (${cls.name})"
                else "class resolved but no parseObject overload hooked",
            )
            Logger.i("roam", "hide_bottom json anchor-armed=$armed class=${cls.name} site=$SITE_JSON_ANCHOR")
            Logger.i("roam", HookRegistry.report())
        }, "bilipnp-bottom-json").apply { isDaemon = true }.start()
    }

    /**
     * 钩 [jsonCls] 上全部「返回 Object 的 `parseObject` 重载」，出口判 `result instanceof TabResponse`
     * 后过滤。返回装上的重载数。
     */
    /** 推荐指引配置类（上游 `JSONPatch.java:203-205` 要丢成 null 的那个）。 */
    private const val GUIDANCE_CLASS =
        "com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig"

    private val guidanceDropped = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 经过解析出口的类名探针（最多 40 个，只打一次）。 */
    private val parsedClassNames: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private fun hookParseObjectAll(
        xp: XposedInterface,
        jsonCls: Class<*>,
        responseCls: Class<*>,
        tag: String,
    ): Int {
        val targets = jsonCls.declaredMethods.filter {
            it.name == BottomBarPolicy.HOST_JSON_METHOD &&
                it.returnType == Any::class.java &&
                it.parameterCount in 1..4
        }
        var armed = 0
        for (m in targets) {
            runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            F, SITE_JSON,
                            "${BottomBarPolicy.JSON_SIG}/$tag/${m.parameterCount}" +
                                "/l${System.identityHashCode(jsonCls) % 1000}",
                        ),
                    )
                    .intercept { chain ->
                        val r = chain.proceed()
                        if (r != null) {
                            // ① 屏蔽个性化推荐指引：上游 JSONPatch 的做法就是把这个类解析出的对象丢成 null。
                            //   2026-10-20 起只允许**这一个精确类名**，其它 JSON 一律不碰。
                            if (r.javaClass.name == GUIDANCE_CLASS &&
                                Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE)
                            ) {
                                if (guidanceDropped.compareAndSet(false, true)) {
                                    Logger.i("roam", "guidance json dropped -> null")
                                }
                                return@intercept null
                            }
                            // ② 一次性探针：记录经过解析出口的类名（最多 40 个），用于确认首页 feed 的
                            //   数据模型（brpc 面 site133 在真机从未命中，就是靠这条找真身）。
                            if (parsedClassNames.size < 40 && parsedClassNames.add(r.javaClass.name)) {
                                Logger.i("roam", "parsed class: ${r.javaClass.name}")
                            }
                        }
                        // ★ 2026-10-20：**同一出口接管「我的」页 JSON 处理**（页面样式 / 隐藏项 / 听视频）。
                        //   原来挂在 site22 的晚装钩上，而首页与「我的」的数据都在启动早期就解析完 ⇒ 不生效。
                        //   这里复用 JsonHookFeature.dispatch（按类名分发；未知类名只是一次字符串比较）。
                        if (ensureGate()) {
                            runCatching { JsonHookFeature.dispatch(r) }
                                .onFailure {
                                    Logger.w("roam", "early dispatch failed: ${it.javaClass.simpleName}: ${it.message}")
                                }
                        }
                        // 热路径纪律：只有解析结果就是 TabResponse 才继续（同一个 Class 对象比较）。
                        if (r != null && r.javaClass === responseCls) {
                            runCatching { applyResponse(r) }
                                .onFailure {
                                    Logger.w("roam", "hide_bottom json filter failed: ${it.javaClass.simpleName}: ${it.message}")
                                }
                        }
                        r
                    }
                armed++
            }.onFailure {
                Logger.w("roam", "hide_bottom json hook failed ($tag/${m.parameterCount}): ${it.javaClass.simpleName}")
            }
        }
        return armed
    }

    /**
     * 过滤点之三（真机实测确实会命中的那条）：`MainResourceManager#w(List<Tab>, int)` ——
     * 全 dex 唯一的「底栏 Tab → 页面项」转换器（`a#g()` 的 `w(bottom,2)`、`S()` 的 `w(bottom,0)`）。
     * 在 `chain.proceed()` 之前删项，转换结果自然就是过滤后的底栏。
     *
     * 2026-10-19 真机日志：装了这个钩子的构建里出现过 `bottom total=5 hidden=3 kept=2`，
     * 说明这条转换路确实被宿主走过（每次会话触发一次，时机偏晚 —— 首页首帧之后）。
     * 因此它和 [installJsonFilter] 两处都保留：谁先到谁生效，重复删除是幂等的（第二次已无项可删）。
     */
    private fun installConvertFilter(xp: XposedInterface, cl: ClassLoader) {
        val sig = BottomBarPolicy.CONVERT_SIG
        val host = runCatching { Class.forName(BottomBarPolicy.HOST_CONVERT_CLASS, false, cl) }.getOrNull()
        val method = host?.declaredMethods?.firstOrNull {
            it.name == BottomBarPolicy.HOST_CONVERT_METHOD &&
                it.parameterCount == 2 &&
                java.util.List::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                it.parameterTypes[1] == Integer.TYPE
        }
        if (method == null) {
            HookRegistry.register(
                F, SITE_CONVERT, sig, resolved = false, armed = false,
                reason = "MainResourceManager#w(List,int) not found",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_CONVERT, "$sig/l${System.identityHashCode(cl) % 1000}"))
                .intercept { chain ->
                    val list = chain.getArg(0)
                    if (list != null) {
                        runCatching { filterBottom(list) }
                            .onFailure { Logger.w("roam", "hide_bottom convert failed: ${it.javaClass.simpleName}: ${it.message}") }
                    }
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE_CONVERT, sig, resolved = true, armed = armed,
            reason = if (armed) "drop hidden/drawer items before Tab->l conversion" else "hook() rejected by framework",
        )
        Logger.i("roam", "hide_bottom convert armed=$armed site=$SITE_CONVERT")
    }

    /**
     * ★★ 2026-10-19 真机时序定论（7.4.0 / 7040300）：底栏的 tab 数据在 **`Application.onCreate` 之前**
     * 就已经装配完 —— 早期探针在 `onPackageLoaded` 装上后立刻命中：
     * ```
     * I BiliNP : early probe: resource.a#k FIRED (before/around host app init)   ← 20:58:03.548
     * I BiliNP : classloader probe: loaders=2 duplicateClasses=false            ← 20:58:06.518（业务钩子）
     * I BiliNP : bottom cache timing[0] ageMs=3076 → [1] 11076 → [2] 19077（只增不减）
     * ```
     * ⇒ 正常装钩（`onHostReady`）**晚了约 3 秒**，`a#k` 与首次 `parseObject` 全部错过，
     * 这就是「四个钩点 armed 但零命中」的最终原因（并非钩点选错）。
     *
     * 因此把**捕获 + 解析出口过滤**提前到 `onPackageLoaded` 安装；配置与签名闸门**延迟到钩子真正
     * 触发时**再判（`android.app.ActivityThread#getApplication` 在 ContentProvider 阶段已可用）。
     * 早装成功后，[install] 里就不再重复装这两条（避免双重钩子），只留转换器那条。
     */
    internal fun installEarly(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        // ① a#k：捕获（并在配置就绪时先过滤一次内存对象）
        runCatching {
            val hostClass = Class.forName(BottomBarPolicy.HOST_HOOK_CLASS, false, cl)
            val method = hostClass.declaredMethods.firstOrNull {
                it.name == BottomBarPolicy.HOST_HOOK_METHOD && it.parameterCount == 1
            } ?: return@runCatching
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_EARLY, "early.k"))
                .intercept { chain ->
                    val result = chain.proceed()
                    val response = chain.args.getOrNull(0)
                    if (response != null) {
                        runCatching { applyResponse(response) }
                            .onFailure { Logger.w("roam", "early k filter failed: ${it.javaClass.simpleName}") }
                    }
                    result
                }
            armed++
        }.onFailure { Logger.w("roam", "early k hook failed: ${it.javaClass.simpleName}") }

        // ② fastjson parseObject：宿主从磁盘缓存重建 tab 时走的那条路（真正的 UI 数据面）
        val responseCls = runCatching {
            Class.forName(BottomBarPolicy.HOST_TAB_RESPONSE_CLASS, false, cl)
        }.getOrNull()
        val jsonCls = runCatching { Class.forName(BottomBarPolicy.HOST_JSON_CLASS, false, cl) }.getOrNull()
        if (responseCls != null && jsonCls != null) {
            armed += hookParseObjectAll(xp, jsonCls, responseCls, "early")
        }
        if (armed > 0) {
            earlyArmed.set(true)
            HookRegistry.register(
                F, SITE_EARLY, "roam.hide_bottom(early.onPackageLoaded)", resolved = true, armed = true,
                reason = "capture + parse-exit filter installed before host app init ($armed hooks)",
            )
        }
        Logger.i("roam", "hide_bottom early armed=$armed (before Application.onCreate)")
    }

    /**
     * 早装版需要的「配置 + 闸门」判定：第一次真正触发时取 Application Context（ContentProvider 阶段
     * 已有），init Prefs 并做一次签名闸门；之后走缓存布尔。
     *
     * 失败一律**放行但不改对象**（宁可不生效，也不在未知宿主上乱动数据）。
     */
    /**
     * 签名 + 配置闸门（结果缓存）。
     *
     * ★★ 2026-12-04 合并（审核 P2）：这里原来有**两份**几乎一样的实现 ——
     *   `ensureGate(ctx)` 供其它早装 feature 复用、`gateOpen()` 是内部版，
     *   唯一差别是后者多打两行日志。两份都在热路径上（每次 `parseObject` / 每次过滤都调），
     *   后续改动极容易只改一份。
     *
     *   现在只有一个入口，日志由 [tag] 控制：传 null 就不打（热路径自动重试不刷屏）。
     *
     * @param ctx 调用方手上的 Context（可为空；空则走 `ActivityThread#getApplication` 兜底）
     * @param tag 日志前缀；null = 静默
     */
    internal fun ensureGate(ctx: android.content.Context? = null, tag: String? = null): Boolean {
        if (gatePass) return true
        val c = ctx ?: earlyAppContext() ?: return false
        runCatching { Prefs.init(c) }
        val ok = runCatching { HostSignature.verify(c) }.getOrDefault(false)
        if (ok) {
            gatePass = true
            if (tag != null) Logger.i("roam", "$tag early gate OPEN (config+signature ready)")
        } else if (tag != null) {
            Logger.w("roam", "$tag early gate CLOSED (signature rejected)")
        }
        return ok
    }

    /** 宿主 Application（ContentProvider 阶段通常已由 `makeApplication` 创建，但 `onCreate` 还没跑）。 */
    private fun earlyAppContext(): Context? {
        earlyCtx?.let { return it }
        val ctx = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null
            at.getMethod("getApplication").invoke(current) as? Context
        }.getOrNull() ?: runCatching {
            Class.forName("android.app.AppGlobals").getMethod("getInitialApplication")
                .invoke(null) as? Context
        }.getOrNull()
        if (ctx != null) earlyCtx = ctx
        return ctx
    }

    /** 解析出口：先记候选（取见过的最大集合），再按配置过滤底栏与顶部标签。 */
    private fun applyResponse(response: Any) {
        // DEBUG：把宿主 TabResponse 完整序列化到外部私有目录，核对 9.21 的 extras/直播头像字段。
        if (com.bilipnp.app.BuildConfig.DEBUG) runCatching {
            val ctx = earlyAppContext() ?: return@runCatching
            val json = Class.forName("com.alibaba.fastjson.JSON", false, response.javaClass.classLoader)
                .getMethod("toJSONString", Any::class.java)
                .invoke(null, response) as? String ?: return@runCatching
            val out = File(ctx.getExternalFilesDir(null), "bilipnp/tab_response_debug.json")
            out.parentFile?.mkdirs()
            out.writeText(json)
        }
        val tabData = fieldValue(response, BottomBarPolicy.FIELD_TAB_DATA) ?: return
        val bottom = fieldValue(tabData, BottomBarPolicy.FIELD_BOTTOM) ?: return
        capture(bottom)
        filterBottom(bottom)
        filterTopTabs(tabData)
        // 「添加其他地区番剧/影视/韩综」已按用户要求删除；这里只保留隐藏游戏中心。
        runCatching { TabInjectFeature.purifyGameTabData(tabData) }
            .onFailure { Logger.w("roam", "purify game failed: ${it.javaClass.simpleName}") }
    }

    /**
     * 顶部标签（`tabData.tab`）过滤 —— 与底栏**同一个口径：勾选 = 隐藏，默认全显示**。
     *
     * 上游 `JSONPatch#customizeHomeTab` 就是 `data.tab.removeIf { keyOf(tab.uri) in set }`；
     * 分类表见 [HomeTabPolicy.URI_KEYS]（直播/推荐/热门/番剧/影视/韩综/其它）。
     *
     * 为什么也放在这个早装的解析出口（而不是只靠 `JsonHookFeature` 的 okhttp 面）：
     * 真机实测 tab 数据在 `Application.onCreate` 之前就装配完（见 [installEarly] 的 KDoc），
     * okhttp JSON 那条路对外面这层「从磁盘缓存重建」的首次装配同样会晚一步。
     * 两处同时过滤是幂等的（第二次已无项可删）。
     */
    private fun filterTopTabs(tabData: Any) {
        val list = fieldValue(tabData, BottomBarPolicy.FIELD_TOP_TABS) ?: return
        @Suppress("UNCHECKED_CAST")
        val items = list as? MutableList<Any?> ?: return
        if (items.isEmpty()) return
        if (!ensureGate(tag = "hide_bottom")) return
        val hidden = HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY))
        if (hidden.isEmpty()) return
        var removed = 0
        for (index in items.indices.reversed()) {
            val item = items.getOrNull(index) ?: continue
            val uri = fieldValue(item, BottomBarPolicy.FIELD_URI) as? String
            val name = fieldValue(item, BottomBarPolicy.FIELD_NAME) as? String
            if (HomeTabPolicy.shouldHideKnown(uri, name, hidden)) {
                if (items.remove(item)) removed++
            }
        }
        // 一次性留痕：把当前顶部标签的（名字 | uri）打出来，便于核对「新征程」这类没登记的入口。
        if (!topTabsLogged) {
            topTabsLogged = true
            val dump = items.take(12).filterNotNull().joinToString(" , ") { t ->
                val n = fieldValue(t, BottomBarPolicy.FIELD_NAME) as? String ?: ""
                val u = fieldValue(t, BottomBarPolicy.FIELD_URI) as? String ?: ""
                "$n|$u"
            }
            Logger.i("roam", "top_tabs now=[$dump] hidden=${hidden.size}")
        }
        if (removed > 0) {
            Logger.i("roam", "top_tabs removed=$removed hidden=${hidden.size} rest=${items.size}")
        }
    }

    /** 记候选：只在「比已知的多」时替换，避免过滤后的列表把候选越洗越少。 */
    private fun capture(bottom: Any) {
        val items = bottom as? List<*> ?: return
        val entries = items.mapNotNull { parseEntry(it, BottomBarPolicy.FIELD_TAB_ID, BottomBarPolicy.FIELD_NAME, BottomBarPolicy.FIELD_URI) }
        if (entries.size > captured.size) {
            captured = entries
            Logger.d("roam", "bottom captured n=${entries.size}")
        }
    }

    /** 过滤 `tabData.bottom`（元素 `MainResourceManager$Tab`：`tabId`/`name`/`uri`）。 */
    internal fun filterBottom(list: Any) {
        @Suppress("UNCHECKED_CAST")
        val items = list as? MutableList<Any?> ?: run {
            Logger.w("roam", "hide_bottom: bottom list is not mutable (${list.javaClass.name})")
            return
        }
        if (items.isEmpty()) return
        // 早装（ContentProvider 阶段）触发时 Prefs 可能还没 init：这里按需取 Application Context
        // 并过一次签名闸门；拿不到就**这一次不改对象**（下次触发再试），绝不在未知宿主上乱动数据。
        if (!ensureGate(tag = "hide_bottom")) return
        // 「底栏 → 净化红点」：先清每个 tab 的数字角标（关注流未读数等），
        // 再走下面的隐藏逻辑 —— 否则 hidden 为空时早退会漏掉这一步。
        if (Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT, false)) {
            if (redDotDump.compareAndSet(false, true)) {
                val tab = items.firstOrNull { it != null }
                Logger.i("roam", "bottom redDot fields=" +
                    (tab?.javaClass?.fields?.joinToString(",") { it.name } ?: "none"))
            }
            val cleared = clearRedDots(items)
            if (cleared > 0) Logger.i("roam", "hide_bottom redDot cleared=$cleared")
        }
        // 2026-12-12 事故修复：用户删掉「我的」后模块菜单入口消失。首次运行新版本时
        // 把底栏配置整体清空一次，保证底栏回到宿主原样（之后不再动用户配置）。
        // 必须在 parseHidden 之前，否则本次仍按旧配置过滤。
        restoreDefaultsOnce()
        val hidden = BottomBarPolicy.parseHidden(hiddenRaw())
        val drawer = drawerOn()
        // 2026-12-12 定案：替换 / 追加在 9.21 上不可用（改 uri 会丢槽位、新 tabId 不画图标），
        // 管理页已移除相关入口，这里也不再应用历史配置，避免继续破坏底栏。
        // 2026-12-12 用户：「增加可以对底栏项目排序」。放在隐藏之前——顺序按 tabId 走，
        // 与隐藏/保留互不影响。
        applyOrder(items)
        // ★ 2026-12-12：宿主按 `pos` 排序且**不允许重复**。删掉一项后剩下的 pos 会断号
        // （例如 1,2,3,5），再追加一项仍然给 pos=5 就撞号 → 宿主丢掉其中一项，
        // 表现正是「删一项再加一项不显示」。这里统一重排成 1..n。
        renumberPos(items)
        // ★ 2026-12-12 修：entries 必须在「替换 / 追加 / 排序」**之后**重新解析。
        //   之前沿用改动前的下标去删项，顺序一变就删错 —— 表现为「没删除但消失了」。
        val entries = items.mapNotNull {
            parseEntry(it, BottomBarPolicy.FIELD_TAB_ID, BottomBarPolicy.FIELD_NAME, BottomBarPolicy.FIELD_URI)
        }
        if (entries.isEmpty()) return
        if (entries.size != items.size) {
            // 有条目读不出 tabId/name：下标会错位，宁可不动也别删错项。
            Logger.w("roam", "hide_bottom: ${items.size - entries.size} items unreadable, skip filtering")
            return
        }
        if (!convertLogged) {
            convertLogged = true
            Logger.i(
                "roam",
                "hide_bottom filter first call n=${entries.size} hidden=${hidden.size} drawer=$drawer " +
                    "after=${items.size}",
            )
        }
        if (hidden.isEmpty() && !drawer) return
        val keep = BottomBarPolicy.plan(entries, hidden, drawer)
        if (keep.size == entries.size) {
            Logger.d("roam", BottomBarPolicy.describe(entries.size, 0, entries.size, drawer))
            return
        }
        // 反向删除：从后往前，避免下标位移。
        var removed = 0
        for (index in entries.indices.reversed()) {
            if (keep.contains(index)) continue
            val target = items.getOrNull(index) ?: continue
            if (items.remove(target)) removed++
        }
        Logger.i("roam", BottomBarPolicy.describe(entries.size, removed, keep.size, drawer))
        // 隐藏/删除做完后如果仍超过 5 格（例如删了 3 项又加了几项），从尾部裁掉多余项；
        // 受保护项（我的）永远保留。
        trimToCapacity(items)
    }

    /** 底栏布局最多容纳 5 项；超出部分从尾部裁掉（不动受保护项）。 */
    private fun trimToCapacity(items: MutableList<Any?>) {
        val max = 5
        if (items.size <= max) return
        var cut = 0
        var index = items.size - 1
        while (items.size > max && index >= 0) {
            val item = items.getOrNull(index)
            val id = idOf(item)
            val name = runCatching { item?.let { fieldValue(it, "name") } as? String }.getOrNull().orEmpty()
            val protected = id == "420" || name == "我的"
            if (!protected && item != null && items.remove(item)) cut++
            index--
        }
        Logger.i("roam", "bottom trimmed cut=$cut n=${items.size}")
        renumberPos(items)
    }

    /**
     * 按 `roam.bottom.order`（逗号分隔的 tabId）重排底栏；未列出的项保持原相对顺序排在后面。
     * 顺序稳定：同一优先级内按原下标，避免每次冷启动顺序抖动。
     */
    private fun applyOrder(items: MutableList<Any?>) {
        val order = BottomBarPolicy.parseOrder(Prefs.string(Prefs.K_ROAM_BOTTOM_ORDER))
        if (order.isEmpty()) return
        val rank = order.withIndex().associate { it.value to it.index }
        val sorted = items.withIndex()
            .sortedWith(compareBy({ rank[idOf(it.value)] ?: Int.MAX_VALUE }, { it.index }))
            .map { it.value }
        if (sorted == items.toList()) return
        items.clear()
        items.addAll(sorted)
        Logger.i("roam", "bottom order applied order=${order.size} items=${items.size}")
    }

    private fun idOf(item: Any?): String = runCatching {
        item?.let { fieldValue(it, BottomBarPolicy.FIELD_TAB_ID) as? String }
    }.getOrNull().orEmpty()

    /**
     * 「底栏恢复默认」一次性迁移（2026-12-12）。
     *
     * 背景：用户把「我的」从底栏删掉后，模块菜单入口（挂在「我的」页）也一起没了，
     * 再也进不去设置。这里在新版本首次运行宿主时把四份底栏配置清空一次，
     * 底栏回到宿主默认 5 项；标记落盘后不再重复执行，避免每次启动覆盖用户自己的配置。
     */
    private fun restoreDefaultsOnce() {
        if (Prefs.bool(Prefs.K_ROAM_BOTTOM_RESTORED)) return
        runCatching {
            Prefs.putLocal(Prefs.K_ROAM_HIDE_BOTTOM_ITEMS, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_ORDER, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_REPLACE, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_ADDED, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_RESTORED, true)
            Logger.i("roam", "bottom restored to defaults (one-time migration)")
        }.onFailure { Logger.w("roam", "bottom restore failed: ${it.javaClass.simpleName}") }
    }

    /**
     * DEBUG 专用：把「添加」写死在宿主进程里做一次实测（不依赖 UI / 广播）。
     *
     * 只跑一次：宿主 filesDir 下的 `bilinp_bottom_seed_v1` 标记存在就跳过。
     * 验证完删除本函数即可。
     */
    private fun debugSeed() {
        val c = appContext ?: return
        val marker = File(c.filesDir, "bilinp_bottom_seed_v1")
        if (marker.exists()) return
        runCatching {
            Prefs.putLocal(
                Prefs.K_ROAM_BOTTOM_ADDED,
                "[{\"tabId\":\"custom_seed1\",\"name\":\"我的收藏\"," +
                    "\"uri\":\"bilibili://user_center/favourite?version=2\"," +
                    "\"icon\":\"http://i0.hdslb.com/bfs/archive/4b0b2c49ffeb4f0c2e6a4cceebeef0aab1c53fe1.png\"}]",
            )
            marker.writeText("1")
            Logger.i("roam", "seed added entry written")
        }
    }

    /** 把每个 tab 的 `pos` 重排成 1..n（宿主排序用，重复会被丢弃）。 */
    private fun renumberPos(items: MutableList<Any?>) {
        var changed = 0
        items.forEachIndexed { index, item ->
            if (item == null) return@forEachIndexed
            val want = index + 1
            if (fieldValue(item, "pos") != want) {
                runCatching {
                    item.javaClass.getDeclaredField("pos").apply { isAccessible = true }.set(item, want)
                }
                changed++
            }
        }
        if (changed > 0) Logger.i("roam", "bottom pos renumbered changed=$changed n=${items.size}")
    }

    private fun parseEntry(item: Any?, idField: String, nameField: String, uriField: String): BottomBarPolicy.BottomEntry? {        if (item == null) return null
        val id = fieldValue(item, idField) as? String ?: ""
        val name = fieldValue(item, nameField) as? String ?: ""
        val uri = fieldValue(item, uriField) as? String ?: ""
        return if (id.isEmpty() && name.isEmpty()) null else BottomBarPolicy.BottomEntry(id, name, uri)
    }

    /** 底栏 tab 的 `redDot` 置 null + `showRedDotOnTab` 置 false = 宿主按「无角标」渲染。 */
    internal fun clearRedDots(items: List<*>): Int {
        var cleared = 0
        for (item in items) {
            if (item == null) continue
            var touched = false
            if (fieldValue(item, "redDot") != null) {
                val ok = runCatching {
                    item.javaClass.getField("redDot").set(item, null)
                    true
                }.getOrDefault(false)
                if (ok) touched = true
            }
            if (fieldValue(item, "showRedDotOnTab") == true) {
                val ok = runCatching {
                    item.javaClass.getField("showRedDotOnTab").setBoolean(item, false)
                    true
                }.getOrDefault(false)
                if (ok) touched = true
            }
            if (touched) cleared++
        }
        return cleared
    }

    private fun fieldValue(target: Any, name: String): Any? = runCatching {
        target.javaClass.getField(name).get(target)
    }.getOrNull()
}
