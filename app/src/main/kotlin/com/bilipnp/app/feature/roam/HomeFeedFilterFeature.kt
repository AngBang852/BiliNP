package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首页推荐流过滤的 **brpc 面**（site133）——「按类型 / 按关键词」在真机上真正生效的地方。
 *
 * ## 为什么要有这一条（2026-10-19 真机确认）
 *
 * JSON 面（`BaseTMApiParser#(JSONArray)->List`，site5）在同一份日志里**一次都不命中**：
 * 装了钩、重启、等 30 秒都没有 `home_filter first call`。而 adblock 早就发现 7.4.0 的首页
 * 走的是 **brpc**：`com.bilibili.pegasus.utils.BrpcRespConverterKt#a(List)`
 * （见 [AdblockFeature] site10）。所以「按类型/按关键词」必须也挂在这条转换器上，
 * 否则用户在菜单里勾得再认真，首屏也不会少一张卡。
 *
 * ## 判定口径
 *
 * 与 JSON 面完全一致：[HomeCardFilter.shouldFilter]（同一个纯逻辑引擎、同一套配置键），
 * 只是「宿主卡 → 中立事实」的抽取方式从 `JSONObject` 换成**反射读对象字段**。
 * 字段名同时尝试驼峰与下划线两套（宿主的 model 类在不同版本里换过命名），
 * 读不到就当作该维度缺失（宁漏勿误杀）。
 *
 * 纪律：
 * 配置为空 ⇒ 零动作（[HomeFilterConfig.isConfigured]）；
 * 过滤失败一律放行原列表（异常不落到宿主）；
 * 只记数量（dropped/kept），不记卡片标题。
 */
internal object HomeFeedFilterFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 133
    internal const val SIG = "roam.home_filter(brpc-converter)"

    private const val BRPC_CONVERTER = "com.bilibili.pegasus.utils.BrpcRespConverterKt"
    /** 9.20+ 首页数据模型；`getItems()` 是最终渲染用的卡列表。 */
    private const val PEGASUS_RESPONSE = "com.bilibili.pegasus.data.base.PegasusResponse"

    /** 非首页页面的包名标记（命中即不过滤）。 */
    private val NON_HOME_MARKERS = listOf("channel", "category", "rank", "topic", "search")

    /** 已记过日志的调用点。 */
    private val callerLogged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val firstCall = AtomicBoolean(false)
    private val firstSample = AtomicBoolean(false)
    private val earlyInstalled = AtomicBoolean(false)

    /** 入口先行模式：在 onPackageLoaded 就先挂，避免首屏缓存数据在 onHostReady 前已装配。 */
    internal fun installEarly(xp: IHookBridge, cl: ClassLoader) {
        if (!earlyInstalled.compareAndSet(false, true)) return
        runCatching { armPegasusResponse(xp, cl, null) }
            .onFailure { Logger.w("roam", "home_filter early arm failed: ${it.javaClass.simpleName}") }
    }

    internal fun install(xp: IHookBridge, cl: ClassLoader, appContext: Context) {
        Logger.i("roam", "home_filter install begin")
        // 先装实际出口：9.21 的 PegasusFeedResponse.onDataSuccess 必须在回包到达前挂上，
        // 即使总闸读取异常，也不能让首页过滤完全失效。
        armPegasusResponse(xp, cl, appContext)
        if (!RoamFeature.enabled()) {
            HookRegistry.register(F, SITE, SIG, resolved = true, armed = false, reason = "roam feature off (gate)")
            return
        }
        val ok = runCatching blk@{
            val conv = Class.forName(BRPC_CONVERTER, false, cl)
            val m = conv.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterCount == 1 &&
                    java.util.List::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return@blk false
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (r !is List<*>) return@intercept r
                    val out = runCatching { filter(r, appContext) }.getOrElse {
                        Logger.w("roam", "home_filter brpc failed: ${it.javaClass.simpleName}: ${it.message}")
                        null
                    }
                    out ?: r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = ok,
            reason = if (ok) "filter home feed cards on the brpc converter output" else "$BRPC_CONVERTER#a(List) not found",
        )
        Logger.i("roam", "home_filter brpc armed=$ok site=$SITE")
    }

    /** 按配置过滤转换器输出；配置为空 / 未启用时返回 null（调用方放行原列表）。 */
    /**
     * 只在**首页推荐流**上过滤。
     *
     * 2026-10-20 真机事故：这个转换器不是首页专用的，分区 / 频道 / 排行等页面也走它；
     * 在那里删卡片会让宿主认为数据不完整 → 页面直接「加载失败」。
     * 这里用调用栈给个白名单式排除：命中分区/频道/排行/话题这些包名就**原样放行**，
     * 并把首次见到的调用点打进日志（便于以后扩名单）。
     */
    private fun isNonHomeCaller(): Boolean {
        val frames = Throwable().stackTrace
        var hit = false
        for (f in frames) {
            val n = f.className
            if (n.startsWith("io.github.angbang852") || n.startsWith("java.") || n.startsWith("android.")) continue
            if (NON_HOME_MARKERS.any { n.contains(it, ignoreCase = true) }) {
                hit = true
                break
            }
        }
        if (!hit) return false
        if (callerLogged.add(frames.firstOrNull { !it.className.startsWith("io.github.angbang852") }?.className.orEmpty())) {
            Logger.i(
                "roam",
                "home_filter skip non-home caller: " +
                    frames.filter { !it.className.startsWith("io.github.angbang852") }
                        .take(3).joinToString(" <- ") { "${it.className}#${it.methodName}" },
            )
        }
        return true
    }

    /**
     * 9.20+ 首页真正的卡列表出口：`PegasusResponse#getItems()`。
     * `BrpcRespConverterKt` 在 9.21 已不存在；只靠旧 brpc 钩点会 `armed=false`。
     */
    private fun armPegasusResponse(xp: IHookBridge, cl: ClassLoader, appContext: Context?) {
        Logger.i("roam", "home_filter arm begin")
        // 9.21 首页实际可能走 PegasusResponseWrapper（及 PegasusResponse），两个都接。
        // 数据对象构造时先过滤一次：比等 UI 调 getItems 更早，适用于缓存/首屏。
        runCatching {
            val cls = Class.forName(PEGASUS_RESPONSE, false, cl)
            for (ctor in cls.declaredConstructors) {
                if (ctor.parameterCount != 3 ||
                    !java.util.List::class.java.isAssignableFrom(ctor.parameterTypes[0])
                ) continue
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 135, "roam.home_filter(PegasusResponse.ctor${ctor.parameterCount})"))
                    .intercept { chain ->
                        val args = chain.args
                        val src = args.getOrNull(0) as? List<*>
                        if (src == null) return@intercept chain.proceed()
                        val filtered = runCatching {
                            filter(src, appContext ?: Prefs.appContext, checkCaller = false)
                        }.getOrNull()
                        if (filtered == null) chain.proceed()
                        else chain.proceed(arrayOf(filtered, args.getOrNull(1), args.getOrNull(2)))
                    }
                Logger.i("roam", "home_filter PegasusResponse ctor armed")
            }
        }.onFailure { Logger.w("roam", "home_filter PegasusResponse ctor failed: ${it.javaClass.simpleName}") }
        // 9.21 的实际首页回包回调：`dzd0$a.onDataSuccess(PegasusFeedResponse)`。
        // 这是 PegasusFeedResponse.items 的读取点，比 getItems() 更准确。
        runCatching {
            val cls = Class.forName("dzd0\$a", false, cl)
            val callback = cls.declaredMethods.firstOrNull {
                it.name == "onDataSuccess" && it.parameterCount == 1
            } ?: return@runCatching
            callback.isAccessible = true
            xp.hook(callback)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 136, "roam.home_filter(PegasusFeedResponse.onDataSuccess)"))
                .intercept { chain ->
                    val response = chain.args.getOrNull(0)
                    val items = read(response ?: return@intercept chain.proceed(), "items")
                    if (items is MutableList<*>) {
                        val filtered = runCatching {
                            filter(items, appContext ?: Prefs.appContext, checkCaller = false)
                        }.getOrNull()
                        if (filtered != null) {
                            runCatching {
                                @Suppress("UNCHECKED_CAST")
                                val mutable = items as MutableList<Any?>
                                mutable.clear()
                                mutable.addAll(filtered as Collection<Any?>)
                            }
                        }
                    }
                    chain.proceed()
                }
            Logger.i("roam", "home_filter PegasusFeedResponse.onDataSuccess armed")
        }.onFailure { Logger.w("roam", "home_filter PegasusFeedResponse hook failed: ${it.javaClass.simpleName}") }

        for (className in listOf(
            PEGASUS_RESPONSE,
            "com.bilibili.pegasus.data.request.PegasusResponseWrapper",
        )) {
            runCatching {
                val cls = Class.forName(className, false, cl)
                val getter = cls.declaredMethods.firstOrNull {
                    it.name == "getItems" && it.parameterCount == 0 &&
                        java.util.List::class.java.isAssignableFrom(it.returnType)
                } ?: return@runCatching
                getter.isAccessible = true
                xp.hook(getter)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 134, "roam.home_filter($className.getItems)"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val list = r as? List<*> ?: return@intercept r
                        // 首页推荐卡出口不要再做调用栈标记过滤；9.21 的 T1.D0/l2
                        // 调用链会被误判成非首页，导致广告整页放行。
                        val filtered = runCatching {
                            filter(list, appContext ?: Prefs.appContext, checkCaller = false)
                        }.onFailure {
                            Logger.w("roam", "home_filter getItems filter failed: ${it.javaClass.simpleName}: ${it.message}")
                        }.getOrNull()
                        filtered ?: r
                    }
                Logger.i("roam", "home_filter pegasus getItems armed: $className")
            }.onFailure { Logger.w("roam", "home_filter pegasus hook failed($className): ${it.javaClass.simpleName}") }
        }
    }

    private fun filter(src: List<*>, appContext: Context?, checkCaller: Boolean = true): List<*>? {
        if (checkCaller && isNonHomeCaller()) return null
        val ctx = appContext ?: return null
        // 没有「过滤推荐内容」总开关：只看有没有配置（-19 结论）。
        // ★ 2026-12-14 性能：read + compileRegexes 改成按代次缓存的快照。
        //   原来这里每次调用都重读 20+ 个 SP 键 + 重编正则，实测单次 13~15ms，
        //   而 getItems 是每页/每帧都会进的路径（90+51 次调用 = 2 秒纯模块开销）。
        val snapshot = HomeFilterConfig.readCached(ctx)
        val config = snapshot.config
        val regexes = snapshot.regexes
        if (firstCall.compareAndSet(false, true)) {
            Logger.i(
                "roam",
                "home_filter config configured=${HomeFilterConfig.isConfigured(config)} types=${config.filterTypes.size} " +
                    "kw=${config.titleKeywords.size + config.reasonKeywords.size + config.upNames.size} " +
                    "dur=${config.durationRange != null} play=${config.playRange != null} " +
                    "comment=${config.commentRange != null} like=${config.likeRange != null} " +
                    "cats=${config.categories.size} chans=${config.channels.size} uids=${config.uids.size}",
            )
        }
        if (!HomeFilterConfig.isConfigured(config)) return null
        // ★★ 2026-12-14 第三轮：同一批卡会被宿主反复取（真机 `getItems` 每 10 秒 50+ 次，
        //   每次我们自己 1.29ms，全花在 [factsOf] 的逐卡反射上）。
        //   输入列表**同一个实例、同长度、首尾元素也是同一批对象、配置代次没变**时，
        //   直接返回上次的结果 —— 严格来说只跳过"输入确实没变"的重复计算。
        cachedFilterOf(src, Prefs.generation)?.let { return it }
        val out = ArrayList<Any?>(src.size)
        var dropped = 0
        for (item in src) {
            if (item == null) continue
            val facts = factsOf(item)
            runCatching { HomeTaxonomy.observeRname(facts.category) }
            // 只按宿主官方字段判定：cardGoto / cardType / goTo（以及 holderType 兜底），
            // 不再用标题/推荐理由做文案匹配。
            if (HomeCardFilter.shouldFilter(facts, config, regexes)) {
                dropped++
            } else {
                out.add(item)
            }
        }
        if (src.isNotEmpty() && firstSample.compareAndSet(false, true)) {
            Logger.i(
                "roam",
                "home_filter brpc first call n=${src.size} types=${config.filterTypes.size} " +
                    "kw=${config.titleKeywords.size + config.reasonKeywords.size + config.upNames.size}",
            )
            // 一次性采样真实卡片类型，供「按类型过滤」清单核对 9.21 的信息流形态。
            for (item in src.take(40)) {
                if (item == null) continue
                val f = factsOf(item)
                val typeMatch = config.filterTypes.any { t ->
                    HomeCardFilter.typeTokenMatch(f.cardGoto, t) ||
                        HomeCardFilter.typeTokenMatch(f.cardType, t) ||
                        HomeCardFilter.typeTokenMatch(f.goTo, t)
                }
                Logger.i(
                    "roam",
                    "home_card cardGoto=${f.cardGoto} cardType=${f.cardType} goTo=${f.goTo} " +
                        "typeMatch=$typeMatch cat=${f.category} ch=${f.channel} dur=${f.durationSec}",
                )
            }
        }
        if (dropped > 0) {
            Logger.i("roam", "home_filter brpc dropped=$dropped kept=${out.size}")
        }
        // ★ 2026-10-20 真机反馈「分区页面加载失败」：这条转换器不只服务首页 —— 把整页清空交给宿主，
        //   宿主会直接把该页判成"加载失败"。所以**一页不留就整页放行**（宁漏勿误杀）。
        if (out.isEmpty() && src.isNotEmpty()) {
            Logger.w("roam", "home_filter brpc would empty the page -> keep original (${src.size})")
            return null
        }
        rememberFilter(src, Prefs.generation, out)
        return out
    }

    // 过滤结果缓存（同一批卡反复 getItems 时不重复反射）----
    @Volatile private var fSrc: List<*>? = null
    @Volatile private var fOut: List<*>? = null
    @Volatile private var fGen: Long = Long.MIN_VALUE
    @Volatile private var fSize: Int = -1
    @Volatile private var fFirst: Any? = null
    @Volatile private var fLast: Any? = null

    private fun cachedFilterOf(src: List<*>, gen: Long): List<*>? {
        if (fSrc !== src) return null
        if (fGen != gen) return null
        if (src.size != fSize) return null
        if (src.isNotEmpty() && (src[0] !== fFirst || src[src.size - 1] !== fLast)) return null
        return fOut
    }

    private fun rememberFilter(src: List<*>, gen: Long, out: List<*>) {
        fFirst = if (src.isEmpty()) null else src[0]
        fLast = if (src.isEmpty()) null else src[src.size - 1]
        fSize = src.size
        fOut = out
        fGen = gen
        fSrc = src
    }

    /**
     * 宿主卡对象 → [HomeCardFilter.CardFacts]。
     *
     * 字段名两套都试（驼峰 / 下划线）：`cardGoto|card_goto`、`cardType|card_type`、`goto`、
     * `title`、`rcmdReason|rcmd_reason`、`coverLeftText1|cover_left_text_1`；
     * `args` 里取 `upId|up_id`、`upName|up_name`、`rname`、`tname`；
     * `playerArgs|player_args` 里取 `duration`。读不到 = null/0（该维度不参与判定）。
     */
    internal fun factsOf(item: Any): HomeCardFilter.CardFacts {
        val args = read(item, "args")
        val playerArgs = read(item, "playerArgs", "player_args")
        // 9.20+ 的卡对象是 `PegasusHolderData` 实现，类型在 `getHolderType()` 里；
        // 普通字段读不到时用它兜底，避免「按类型过滤」在新模型上整条失效。
        // 2026-12-14：走缓存（原来每次 getMethod，未命中还抛异常）。
        val holderType = callGetter(item, "getHolderType") as? String
        return HomeCardFilter.CardFacts(
            cardGoto = asText(read(item, "cardGoto", "card_goto")),
            cardType = asText(read(item, "cardType", "card_type")) ?: holderType,
            goTo = asText(read(item, "goto", "goTo")),
            title = asText(read(item, "title")),
            reason = asText(read(item, "rcmdReason", "rcmd_reason")),
            upName = asText(args?.let { read(it, "upName", "up_name") }),
            uid = (args?.let { read(it, "upId", "up_id") } as? Number)?.toLong() ?: 0L,
            coverLeftText = asText(read(item, "coverLeftText1", "cover_left_text_1"))
                ?: asText(callGetter(item, "getCoverLeftText1")),
            coverRightText = asText(read(item, "coverRightText1", "cover_right_text_1"))
                ?: asText(callGetter(item, "getCoverRightText1")),
            // 2026-12-24 修正：9.25 的 PlayerArgs 里**没有** duration 字段
            //   （dexdump 实测字段表：aid/cid/clipStart/contentMode/epid/fakeDuration/…），
            //   时长在 `fakeDuration`（int，秒）。上游 BiliRoamingX 的
            //   PegasusPatch 也是 `playerArgs.fakeDuration` 取时长、JSON 面取
            //   `player_args.duration`。原来只读 duration ⇒ 恒为 0 ⇒ 按时长过滤整条失效。
            durationSec = (playerArgs?.let { read(it, "fakeDuration", "duration") } as? Number)?.toInt() ?: 0,
            category = asText(args?.let { read(it, "rname") }),
            channel = asText(args?.let { read(it, "tname") }),
        )
    }

    /**
     * 反射成员缓存（2026-12-14 性能事故修复）。
     *
     * ## 为什么
     *
     * 真机热点统计：`PegasusResponse#getItems` 我们自己 **27.9ms/次**（64 次 = 1.79 秒），
     * `PegasusResponseWrapper#getItems` 16ms/次。这些时间**不在配置读取上**，
     * 而在 [factsOf] 的逐卡反射：每张卡 8 个维度 × 每个维度 1~2 个候选名字 ×
     * （`getField` + `getMethod` 两次查找）。
     *
     * `Class.getField` / `getMethod` **找不到时会抛 NoSuchFieldException /
     * NoSuchMethodException**，异常构造（填栈）在 ART 上是微秒级，一页 20 张卡
     * 就是几百次异常 ⇒ 十几毫秒。这里把「找到的成员」和「确实不存在」都缓存住，
     * 稳态下零查找、零异常。
     */
    private object ReflectCache {
        /** 找到：Field/Executable；找不到：MISS。 */
        private val MISS = Any()

        private val fields = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private val methods = java.util.concurrent.ConcurrentHashMap<String, Any>()

        fun fieldOrNull(cls: Class<*>, name: String): java.lang.reflect.Field? {
            val key = cls.name + "#" + name
            val cached = fields[key]
            if (cached != null) return cached as? java.lang.reflect.Field
            val f = runCatching { cls.getField(name) }.getOrNull()
            fields[key] = f ?: MISS
            return f
        }

        fun methodOrNull(cls: Class<*>, name: String): java.lang.reflect.Method? {
            val key = cls.name + "#" + name
            val cached = methods[key]
            if (cached != null) return cached as? java.lang.reflect.Method
            val m = runCatching { cls.getMethod(name) }.getOrNull()
            methods[key] = m ?: MISS
            return m
        }
    }

    /** 依名字顺序读公有字段，再退回 `getXxx()` getter（9.21 的 PegasusHolderData 走 getter）。 */
    private fun read(target: Any, vararg names: String): Any? {
        val cls = target.javaClass
        for (name in names) {
            ReflectCache.fieldOrNull(cls, name)?.let { return runCatching { it.get(target) }.getOrNull() }
            val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
            ReflectCache.methodOrNull(cls, getter)?.let { return runCatching { it.invoke(target) }.getOrNull() }
        }
        return null
    }

    private fun callGetter(target: Any, name: String): Any? =
        ReflectCache.methodOrNull(target.javaClass, name)?.let {
            runCatching { it.invoke(target) }.getOrNull()
        }

    private fun asText(v: Any?): String? = when (v) {
        null -> null
        is String -> v.ifEmpty { null }
        else -> v.toString()
    }
}
