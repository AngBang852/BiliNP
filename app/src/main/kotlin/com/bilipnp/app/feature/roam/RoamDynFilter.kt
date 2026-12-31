package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoListFilter
import com.bilipnp.app.core.hook.IHookBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「关注页动态过滤（dyn filter）」子系统（2026-12-31 审核修复 P2-2：从 RoamFeature.kt 搬出，
 * 27 个成员 / 约 825 行）。
 *
 * 内容：installDynFilter / installDynFilterOnly、shouldDropDyn、dynMatchText / dynPromoText /
 * dynUserName / dynUid / dynTopic / dynFacts / dynCardType、collectProtoStrings、hasGoodsModule、
 * filterDynReply、hasMethod、Quad、DYN_MOSS / DYN_PKG 与各诊断计数。
 * 原 RoamFeature 保留 `F` 别名与 `installDynFilterOnly` 薄委托（见其文件头）。
 */
internal object RoamDynFilter {

    internal const val F = HookRegistry.FEATURE_ROAM


    /** 净化动态锚点（classes11 dump 实测…?026-10-13）…?*/
    private const val DYN_MOSS = "com.bapis.bilibili.app.dynamic.v2.DynamicMoss"

    private const val DYN_PKG = "com.bapis.bilibili.app.dynamic.v2"


    /** 关注页过滤的一次性诊断标志（…?installDynFilter）…?*/
    private val dynDiag = AtomicBoolean(false)


    /** 异步/grpc 回调是否进来过（一次性诊断）…?*/
    private val dynAsyncDiag = AtomicBoolean(false)


    /** 关注页回包探针是否已打印（一次性诊断）…?*/
    private val dynReplyDiag = AtomicBoolean(false)


    /** 第二个探针（外层消息的方法可见性）是否已打印…?*/
    private val dynProbe2Diag = AtomicBoolean(false)


    /** 关注页累计过滤掉的条目数（日志用）…?*/
    private val dynDropCount = java.util.concurrent.atomic.AtomicInteger(0)


    /** 「过滤购物推广动态」累计移除条数（日志用）。 */
    private val dynPromoDropCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val dynGoodsDiag = AtomicBoolean(false)

    private val dynGoodsCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val dynModuleDiag = AtomicBoolean(false)


    /** 入口先行模式只装动态页过滤（不装其它漫游功能）。 */
    internal fun installDynFilterOnly(xp: IHookBridge, cl: ClassLoader) {
        installDynFilter(xp, cl)
    }


    private fun installDynFilter(xp: IHookBridge, cl: ClassLoader) {
        val sig = "roam.dyn_filter(dynAll+dynVideo)"
        // ★★ 2026-12-03 动态页六项过滤（类型/关键词/时长/播放/评论/点赞）**已整块删除**，
        //   菜单里只剩「移除 up主的推荐」（见 `DynamicMenu.kt` 类注释；`PAGE_DYN_TYPES` /
        //   `PAGE_DYN_KEYWORD` 两个页面已无导航入口，属孤儿分派）。
        //   ⇒ 下面这些值**故意**保持为空，它们是"下线状态"，不是漏接线。
        //   `installDynFilter` 仍然要跑，因为「移除 up主的推荐」还要生效。
        //   ⚠️ 若要恢复过滤，必须**同时**做两件事，只做一边就是僵尸开关：
        //   ① 把下面三处换成从 `Prefs` 读（键见 `DynFilterPolicy` / `Prefs.K_ROAM_DYN_*`）；
        //   ② 恢复 `DynamicMenu` 的入口行。
        val types = emptySet<Int>()
        val typesEnabled = false
        // 「按关键词过滤」四组（内容 / UP主名 / UID / 话题），…[DynFilterPolicy.KeywordRules]…
        // 四组各自有开关（2026-10-22 子…4 项都要有开关）——关掉的组不参与过滤…
        // 读配置的小工具：下线状态下**没有调用点**（恢复过滤时用它，免得重写四组拼接）。
        @Suppress("unused")
        fun group(enabledKey: String, dataKey: String): Set<String> =
            if (Prefs.bool(enabledKey, true)) {
                DynFilterPolicy.parseKeywords(Prefs.string(dataKey))
            } else {
                emptySet()
            }
        val kwRules = DynFilterPolicy.KeywordRules(
            content = emptySet(), up = emptySet(), uid = emptySet(), topic = emptySet(),
            contentRegex = false,
        )
        // 区间过滤同样随 2026-12-03 下线（键 `roam.dyn.*_filter` 保留只为备份兼容）
        val ranges = emptyList<HomeRangeFilter.Range?>()
        val anyRange = false
        val hideUpRecommend = Prefs.bool(Prefs.K_ROAM_DYN_HIDE_UP_RECOMMEND, false)
        val hidePromo = Prefs.bool(Prefs.K_ROAM_DYN_HIDE_PROMO, false)
        if ((!typesEnabled || types.isEmpty()) && kwRules.isEmpty && !anyRange &&
            !hideUpRecommend && !hidePromo
        ) {
            HookRegistry.register(F, 8, sig, true, false, reason = "no dyn filter configured")
            return
        }
        // 正则模式键 `roam.dyn.regex` 随过滤下线一起停用（原 `val regexMode = …` 只算不用，2026-12-04 删）
        var hooked = 0
        val ok = runCatching {
            val moss = Class.forName(DYN_MOSS, false, cl)
            // ★ 2026-12-04：`Quad` 原来还带 `clear` / `addAll` 两个字段，循环体里**从未使用**
            //   （实际改动在 `filterDynReply` 内部，方法名也写死在那里）。删掉这两个死字段。
            for ((method, reqSimple, replySimple) in listOf(
                Quad("dynAll", "DynAllReq", "DynAllReply"),
                Quad("dynVideo", "DynVideoReq", "DynVideoReply"),
                // 2026-12-18：关注页还会走这两个「个人」/「增量更新」接口，
                // 回复没有 getDynamicList，直接带 getListList（list<DynamicItem>）。
                Quad("dynAllPersonal", "DynAllPersonalReq", "DynAllPersonalReply"),
                Quad("dynVideoPersonal", "DynVideoPersonalReq", "DynVideoPersonalReply"),
            )) {
                val reqCls = Class.forName("$DYN_PKG.${reqSimple}", false, cl)
                val replyCls = Class.forName("$DYN_PKG.${replySimple}", false, cl)
                // 9.21 只有异步版 `dynAll(Req, MossResponseHandler)`（同步版已消失）：
                // 同步版存在才装，不再因为找不到它整块 continue（2026-12-03 真机 MISSED 根因）。
                val m = runCatching { moss.getDeclaredMethod(method, reqCls) }.getOrNull()
                val isFlat = replySimple.contains("Personal")
                val getDynamicList = if (isFlat) {
                    runCatching { replyCls.getDeclaredMethod("getListList") }.getOrNull()
                } else {
                    runCatching { replyCls.getDeclaredMethod("getDynamicList") }.getOrNull()
                }
                if (m != null && getDynamicList != null) {
                    val id = HookRegistry.makeId(F, 8, "$sig#$method")
                    xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            if (dynAsyncDiag.compareAndSet(false, true)) {
                                Logger.i("roam", "dyn sync enter: $method")
                            }
                            val r = chain.proceed() ?: return@intercept null
                            runCatching {
                                filterDynReply(r, flat = isFlat) { item ->
                                    shouldDropDyn(
                                        item, types, typesEnabled,
                                        kwRules, ranges, anyRange, hideUpRecommend, hidePromo,
                                    )
                                }
                            }.getOrElse { r }
                        }
                    hooked++
                }
                // …2026-10-22：`dynAll` / `dynVideo` 还有**异步重载** `(Req, MossResponseHandler) -> void`…
                //   关注页实际走的就是它（真机取证：同步入口没有日志、过滤不生效）…
                //   做法：把 handler 换成动态代理，…`onNext` 里过滤回包再转交给原 handler…
                val handlerCls = runCatching {
                    Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, cl)
                }.getOrNull()
                val async = handlerCls?.let {
                    runCatching { moss.getDeclaredMethod(method, reqCls, it) }.getOrNull()
                }
                if (async != null && handlerCls != null) {
                    val asyncId = HookRegistry.makeId(F, 8, "$sig#$method-async")
                    xp.hook(async).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(asyncId).intercept { chain ->
                            val origin = chain.getArg(1) ?: return@intercept chain.proceed() ?: null
                            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                                handlerCls.classLoader, arrayOf(handlerCls),
                            ) { _, mm, margs ->
                                val args = margs ?: emptyArray()
                                if (mm.name == "onNext" && args.isNotEmpty()) {
                                    val a0 = args[0]
                                    if (a0 != null) {
                                        // ★ 2026-12-18 修复：过滤结果必须写回 args[0] 再转交原 handler，
                                        //   原来只调用 filterDynReply 却丢弃返回值，宿主仍拿到原列表。
                                        val filtered = runCatching {
                                            filterDynReply(a0, flat = isFlat) { item ->
                                                shouldDropDyn(
                                                    item, types, typesEnabled,
                                                    kwRules, ranges, anyRange, hideUpRecommend, hidePromo,
                                                )
                                            }
                                        }.getOrElse { a0 }
                                        args[0] = filtered
                                    }
                                }
                                try {
                                    mm.invoke(origin, *args)
                                } catch (e: java.lang.reflect.InvocationTargetException) {
                                    throw (e.targetException ?: e)
                                }
                            }
                            chain.proceed(arrayOf(chain.getArg(0), proxy))
                        }
                    hooked++
                }
            }
            // …再挂一…gRPC stub（`DynamicGrpc$DynamicStub#dynAll/dynVideo`，形参是 StreamObserver）：
            //   若宿主绕…Moss 直接…stub，前两处钩子就一个都不会响（真机已观测到这种情况）…
            val streamObserver = runCatching {
                Class.forName("io.grpc.stub.StreamObserver", false, cl)
            }.getOrNull()
            val grpcCls = runCatching {
                Class.forName("com.bapis.bilibili.app.dynamic.v2.DynamicGrpc\$DynamicStub", false, cl)
            }.getOrNull()
            if (grpcCls != null && streamObserver != null) {
                for (m in grpcCls.declaredMethods) {
                    if (m.name != "dynAll" && m.name != "dynVideo") continue
                    if (m.parameterCount != 2 || !streamObserver.isAssignableFrom(m.parameterTypes[1])) continue
                    val id = HookRegistry.makeId(F, 8, "$sig#grpc#${m.name}")
                    runCatching {
                        xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept { chain ->
                                val origin = chain.getArg(1)
                                if (origin == null) return@intercept chain.proceed() ?: null
                                val proxy = java.lang.reflect.Proxy.newProxyInstance(
                                    streamObserver.classLoader, arrayOf(streamObserver),
                                ) { _, mm, margs ->
                                    val args = margs ?: emptyArray()
                                    if (mm.name == "onNext" && args.isNotEmpty()) {
                                        val a0 = args[0]
                                        if (a0 != null) {
                                            if (dynAsyncDiag.compareAndSet(false, true)) {
                                                Logger.i(
                                                    "roam",
                                                    "dyn grpc onNext: cls=${a0.javaClass.simpleName}",
                                                )
                                            }
                                            val filtered = runCatching {
                                                filterDynReply(a0) { item ->
                                                    shouldDropDyn(
                                                        item, types, typesEnabled,
                                                        kwRules, ranges, anyRange, hideUpRecommend, hidePromo,
                                                    )
                                                }
                                            }.getOrElse { a0 }
                                            args[0] = filtered
                                        }
                                    }
                                    try {
                                        mm.invoke(origin, *args)
                                    } catch (e: java.lang.reflect.InvocationTargetException) {
                                        throw (e.targetException ?: e)
                                    }
                                }
                                chain.proceed(arrayOf(chain.getArg(0), proxy))
                            }
                        hooked++
                    }
                }
            }
            hooked > 0
        }.getOrElse { false }
        HookRegistry.register(
            F, 8, sig, resolved = true, armed = ok,
            reason = if (ok) {
                "dynamic list filtered on $hooked reply(s) (types=${if (typesEnabled) types.size else 0}, " +
                    "kw=${kwRules.content.size}/${kwRules.up.size}/${kwRules.uid.size}/${kwRules.topic.size}, " +
                    "ranges=${ranges.count { it != null }}, promo=$hidePromo)"
            } else {
                "dynAll/dynVideo reflection failed"
            },
        )
        Logger.i(
            "roam",
            "dyn_filter installed ok=$ok hooks=$hooked types=$types($typesEnabled) " +
                "kwRules=$kwRules ranges=$ranges promo=$hidePromo",
        )
    }


    /** 一条回包的 (方法…? 请求…? 回复…? 清空方法, 批量添加方法) 四元组…?*/
    private data class Quad(
        val method: String,
        val req: String,
        val reply: String,
    )

    /**
     * …`DynamicItem.cardTypeValue`（protobuf 枚举 `card_type` 的数字）…
     * 取不到按 0 处理 —…0 不在类型表里，等于不过滤（宁漏勿误杀）…
     */

    /**
     * 动态卡片里是否含「UP主的推荐」商品模块（2026-12-03）。
     *
     * 商品不是独立 cardType，而是卡片 modules 里的一个 protobuf 模块；服务端字段名不稳定，
     * 这里按字段名关键词（recommend / goods / shop / commerce）+ 非空值探测。命中即整卡移除。
     */
    private fun hasGoodsModule(item: Any): Boolean = runCatching {
        val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*> ?: return@runCatching false
        if (dynModuleDiag.compareAndSet(false, true)) {
            val info = modules.take(3).mapNotNull { m ->
                m?.let {
                    it.javaClass.name + ":" + it.javaClass.methods
                        .filter { mm -> mm.parameterCount == 0 && mm.name.startsWith("get") }
                        .filter { mm -> runCatching { mm.invoke(it) != null }.getOrDefault(false) }
                        .map { mm -> mm.name }
                        .take(10)
                }
            }
            Logger.i("roam", "dyn modules=$info")
        }
        // 「UP主的推荐」= `ModuleAdditional` 的 oneof 分支 `goods`（AdditionGoods）或 `up`（AdditionUP）。
        // 2026-12-03 04:35：`getType()` 在真机是 0(none)，不能靠它；改判 oneof 分支是否被设置。
        modules.any { m ->
            m != null && runCatching {
                // 2026-12-30 审核修复：原为每模块 `m.javaClass.methods.firstOrNull{…}`（每次复制方法表），改走按 Class 缓存。
                val add = additionalGetter(m.javaClass)?.invoke(m) ?: return@runCatching false
                val hasGoods = pubMethod(add.javaClass, "hasGoods")?.invoke(add) as? Boolean ?: false
                val hasUp = pubMethod(add.javaClass, "hasUp")?.invoke(add) as? Boolean ?: false
                val case = runCatching {
                    pubMethod(add.javaClass, "getItemCase")?.invoke(add)?.toString()
                }.getOrNull()
                if (dynGoodsCount.getAndIncrement() < 12) {
                    Logger.i("roam", "dyn additional case=$case goods=$hasGoods up=$hasUp")
                }
                hasGoods || hasUp
            }.getOrDefault(false)
        }
    }.getOrDefault(false)


    private fun dynCardType(item: Any): Int = runCatching {
        (pubMethod(item.javaClass, "getCardTypeValue")?.invoke(item) as? Number)?.toInt() ?: 0
    }.getOrDefault(0)


    /**
     * 拼出用于关键词匹配的文本：`modulesList` …`moduleDesc.text` + `extend.origDescList[].origText`…
     *
     * 与上…`DynListBase` 的两处取值逐字对齐（正…+ 转发说明）；任何一步失败都只是少拼一段，
     * 不会让整体判定失败（宁漏勿误杀）…
     */
    private fun dynMatchText(item: Any): String {
        val sb = StringBuilder()
        runCatching {
            val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*> ?: return@runCatching
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { pubMethod(mod.javaClass, "hasModuleDesc")?.invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val desc = runCatching { pubMethod(mod.javaClass, "getModuleDesc")?.invoke(mod) }.getOrNull()
                    ?: continue
                val text = runCatching { pubMethod(desc.javaClass, "getText")?.invoke(desc) as? String }
                    .getOrNull() ?: ""
                sb.append(text)
                // 2026-12-17：9.21 图文卡正文在 moduleDesc.descList[].content（moduleDesc.text 为空）。
                runCatching {
                    val list = pubMethod(desc.javaClass, "getDescList")?.invoke(desc) as? List<*> ?: return@runCatching
                    for (d in list) {
                        if (d == null) continue
                        val c = runCatching {
                            pubMethod(d.javaClass, "getContent")?.invoke(d) as? String
                        }.getOrNull() ?: continue
                        sb.append(' ').append(c)
                    }
                }
            }
        }
        runCatching {
            val extend = pubMethod(item.javaClass, "getExtend")?.invoke(item) ?: return@runCatching
            val origList = runCatching { pubMethod(extend.javaClass, "getOrigDescList")?.invoke(extend) }
                .getOrNull() as? List<*> ?: return@runCatching
            for (d in origList) {
                if (d == null) continue
                val t = runCatching { pubMethod(d.javaClass, "getOrigText")?.invoke(d) as? String }
                    .getOrNull() ?: continue
                sb.append(t)
            }
        }
        return sb.toString()
    }


    /**
     * 「过滤购物推广动态」的判定文本：在 [dynMatchText]（正文 + 转发说明）基础上，
     * 再补 `DynamicItem.desc` 与投稿卡的 `moduleDynamic.dynArchive.title/desc/text`。
     *
     * 每一步都 runCatching，取不到就少拼一段，不让整体判定失败。
     */
    private fun dynPromoText(item: Any, baseText: String? = null): String {
        // 2026-12-30 审核修复：baseText 可由调用方传入（同一张卡已算过 dynMatchText 时不再重扫一遍）。
        val sb = StringBuilder(baseText ?: dynMatchText(item))
        runCatching {
            val desc = pubMethod(item.javaClass, "getDesc")?.invoke(item) as? String
            if (!desc.isNullOrEmpty()) sb.append(' ').append(desc)
        }
        // 2026-12-18：整张动态里所有模块的 proto 子消息都递归取一遍字符串字段
        // （文章卡正文在 moduleDynamic.dynArticle / moduleDesc.descList[].content，
        //  转发卡在 moduleDynamic.dynForward.item，商品/推荐卡在 moduleAdditional…；
        //  逐一枚举分支会一直漏，这里统一递归，深度上限 4、节点上限 300）。
        runCatching {
            val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*>
                ?: return@runCatching
            val budget = intArrayOf(300)
            for (mod in modules) {
                if (mod == null || budget[0] <= 0) continue
                collectProtoStrings(mod, 0, budget, sb)
            }
        }
        return sb.toString()
    }


    /**
     * 递归收集 proto 子消息里的非空字符串（深度上限 4，节点预算 [budget]）。
     * 只进 `com.bapis.bilibili.app.dynamic.v2.` 包内的消息，避免把宿主其它对象也扫一遍。
     * 有 `hasXxx()` 的 getter 先判 has，未设置的 oneof 分支直接跳过（protobuf 会返回默认实例）。
     */
    private fun collectProtoStrings(node: Any, depth: Int, budget: IntArray, sb: StringBuilder) {
        if (depth > 4 || budget[0] <= 0) return
        val methods = runCatching {
            ZERO_ARG_GETTERS.get(node.javaClass)
        }.getOrDefault(emptyList())
        val hasCache = HashMap<String, Boolean>()
        for (m in methods) {
            if (budget[0] <= 0) return
            val name = m.name
            if (name == "getDefaultInstance" || name == "getDefaultInstanceForType" ||
                name == "getDescriptor" || name == "getClass"
            ) continue
            // hasXxx 存在且为 false → 该字段未设置，跳过（避免默认实例占满预算）
            val hasName = "has" + name.removePrefix("get")
            val has = hasCache.getOrPut(hasName) {
                runCatching {
                    pubMethod(node.javaClass, hasName)?.invoke(node) as? Boolean
                }.getOrNull() ?: true
            }
            if (!has) continue
            val v = runCatching { m.invoke(node) }.getOrNull() ?: continue
            when {
                v is String -> if (v.isNotEmpty()) {
                    budget[0]--
                    sb.append(' ').append(v)
                }
                v.javaClass.name.startsWith("com.bapis.bilibili.app.dynamic.v2.") -> {
                    budget[0]--
                    collectProtoStrings(v, depth + 1, budget, sb)
                }
                v is List<*> -> {
                    for (e in v.take(4)) {
                        if (e == null) continue
                        if (e is String && e.isNotEmpty()) {
                            budget[0]--
                            sb.append(' ').append(e)
                        } else if (e.javaClass.name.startsWith("com.bapis.bilibili.app.dynamic.v2.")) {
                            budget[0]--
                            collectProtoStrings(e, depth + 1, budget, sb)
                        }
                    }
                }
            }
        }
    }

    /**
     * 判定一条动态该不该从关注页移除（[installDynFilter] 里组装的四组规则全部在这里生效）…

     */


    private fun shouldDropDyn(

        item: Any?,

        types: Set<Int>,

        typesEnabled: Boolean,

        kwRules: DynFilterPolicy.KeywordRules,

        ranges: List<HomeRangeFilter.Range?>,

        anyRange: Boolean,

        hideUpRecommend: Boolean,

        hidePromo: Boolean,

    ): Boolean {

        if (item == null) return false

        // 2026-12-03：移除 up 主的推荐（动态里的「UP主的推荐」商品区块）。
        // 商品是**卡片内的模块**（不是 cardType），所以按模块字段探测，命中就整卡移除。
        if (hideUpRecommend && (dynCardType(item) == 15 || hasGoodsModule(item))) {
            if (dynGoodsDiag.compareAndSet(false, true)) {
                Logger.i("roam", "dyn goods drop: cardType=${dynCardType(item)}")
            }
            return true
        }

        // 2026-12-30 审核修复（P1-1）：懒求值 —— 只有真的配置了对应规则才做反射取字段/取文本；
        //   原实现无论规则是否为空都会先把 dynMatchText/dynUserName/dynUid/dynTopic 全算一遍
        //   （DynFilterPolicy.shouldFilterByKeywords 第一行就 `if (rules.isEmpty) return false`）。
        //   同一张卡的正文文本最多算一次，推广判定与关键词判定共用。
        var textCache: String? = null
        fun textOf(): String {
            val cached = textCache
            if (cached != null) return cached
            val t = dynMatchText(item)
            textCache = t
            return t
        }

        // 2026-12-17：「过滤购物推广动态」——正文/转发说明/视频标题命中购物链接、
        // 外卖券、口令等推广内容时整卡移除（纯逻辑判定见 [DynPromoPolicy]）。
        if (hidePromo) {
            val base = if (kwRules.content.isNotEmpty()) textOf() else null
            val promoReason = DynPromoPolicy.matchReason(dynPromoText(item, base))
            if (promoReason != null) {
                val n = dynPromoDropCount.incrementAndGet()
                if (n <= 5 || n % 20 == 0) {
                    Logger.i(
                        "roam",
                        "dyn promo drop#$n: cardType=${dynCardType(item)} up=[${dynUserName(item)}] reason=$promoReason",
                    )
                }
                return true
            }
        }

        if (dynDiag.compareAndSet(false, true)) {

            runCatching {

                Logger.i(

                    "roam",

                    "dyn diag: cardType=${dynCardType(item)} up=[${dynUserName(item)}] " +

                        "uid=${dynUid(item)} topic=[${dynTopic(item)}]",

                )

            }

        }

        // 与 DynFilterPolicy.shouldFilterByKeywords 同口径（四组：内容 → UP → UID → 话题），
        // 但每组只在对应规则非空时才取值；空规则集直接 false，零反射。
        val byKeyword = !kwRules.isEmpty && (
            (kwRules.content.isNotEmpty() &&
                DynFilterPolicy.shouldFilterByKeyword(textOf(), kwRules.content, kwRules.contentRegex)) ||
                (kwRules.up.isNotEmpty() &&
                    dynUserName(item)?.takeIf { it.isNotEmpty() }?.let { it in kwRules.up } == true) ||
                (kwRules.uid.isNotEmpty() &&
                    dynUid(item)?.takeIf { it > 0 }?.let { it.toString() in kwRules.uid } == true) ||
                (kwRules.topic.isNotEmpty() &&
                    dynTopic(item)?.takeIf { it.isNotEmpty() }?.let { t ->
                        kwRules.topic.any { it.isNotBlank() && t.contains(it) }
                    } == true)
            )

        val dropped = (typesEnabled && DynFilterPolicy.shouldFilterByType(dynCardType(item), types)) ||
            byKeyword ||
            (anyRange && DynFilterPolicy.shouldFilterByRange(dynFacts(item), ranges))
        if (dropped) {
            val n = dynDropCount.incrementAndGet()
            if (n <= 5 || n % 20 == 0) {
                Logger.i(
                    "roam",
                    "dyn drop#$n: cardType=${dynCardType(item)} up=[${dynUserName(item)}] "
                        + "uid=${dynUid(item)}",
                )
            }
        }
        return dropped

    }




    /**
     * 过滤一条关注页回包里的动态条目（同步入口与异…handler 共用）…
     *
     * ## 真实层级…026-10-22 探针实测，classes11.dex…
     *
     * ```
     * DynAllReply.getDynamicList()   …DynamicList…*消息**，不是列表）
     *      …DynamicList.getListList() / clearList() / addAllList(Iterable)
     * DynVideoReply.getDynamicList() …CardVideoDynList（同样是消息…
     * ```
     *
     * 上一版把 `getDynamicList()` 的返回值直接当…`List` …探针打出 `list=null`…
     * 判定一次都没跑。现在按**两级解析**稳着来：
     * 1. …`getDynamicList()` 得到外层（消息或 List）；
     * 2. 若外层是消息，再取它…`getListList()` 作为条目列表，配 `clearList` / `addAllList`…
     * 3. 任一步取不到就原样返回（宁漏勿误杀）…
     */
    private fun filterDynReply(
        reply: Any,
        flat: Boolean = false,
        shouldDrop: (Any?) -> Boolean,
    ): Any {
        if (flat) {
            // 2026-12-18：DynAllPersonalReply / DynVideoPersonalReply 直接带 getListList，
            // 用 clearList / addAllList 重建（同 DynamicList 的 Builder 契约）。
            val getter = runCatching { pubMethod(reply.javaClass, "getListList") }.getOrNull()
                ?: return reply
            val rebuilt = ProtoListFilter.refilterProtoList(
                reply, getter, "clearList", "addAllList",
            ) { shouldDrop(it) } ?: return reply
            Logger.i("roam", "dyn personal reply rebuilt with filtered list")
            return rebuilt
        }
        val outer = runCatching { pubMethod(reply.javaClass, "getDynamicList")?.invoke(reply) }
            .getOrNull()
        if (dynReplyDiag.compareAndSet(false, true)) {
            runCatching {
                val items = runCatching {
                    outer?.let { pubMethod(it.javaClass, "getListList")?.invoke(it) } as? List<*>
                }.getOrNull()?.size
                Logger.i(
                    "roam",
                    "dyn reply probe: reply=${reply.javaClass.simpleName} " +
                        "outer=${outer?.javaClass?.simpleName} items=$items " +
                        "outerIsList=${outer is List<*>}",
                )
            }
        }
        if (outer == null) return reply
        // 情况 A：外层本身就是条目列表（少数回包形态）
        if (outer is List<*>) {
            if (!hasMethod(reply.javaClass, "clearDynamicList")) return reply
            if (!hasMethod(reply.javaClass, "addAllDynamicList", java.util.Collection::class.java)) {
                return reply
            }
            val getter = runCatching { pubMethod(reply.javaClass, "getDynamicList") }.getOrNull()
                ?: return reply
            return ProtoListFilter.refilterProtoList(
                reply, getter, "clearDynamicList", "addAllDynamicList",
            ) { shouldDrop(it) } ?: reply
        }
        // 情况 B：外层是消息，条目列表在它内部（7.4.0 的实际形态）
        //   …探针实测…026-10-22）：`DynamicList` 只公开 `getListList/getList/getListCount`…
        //   **没有** `clearList()` / `addAllList()` —…这两个只在它…**Builder** 上…
        //   所以可见性检查要…`toBuilder()` 拿到…Builder 做，然后交给
        //   [ProtoListFilter.refilterProtoList]（它正是 toBuilder …clear …addAll …build 这条链）…
        val builderCls = runCatching {
            pubMethod(outer.javaClass, "toBuilder")?.invoke(outer)!!.javaClass
        }.getOrNull() ?: return reply
        val okGet = hasMethod(outer.javaClass, "getListList")
        val okClear = hasMethod(builderCls, "clearList")
        val okAdd = hasMethod(builderCls, "addAllList", java.lang.Iterable::class.java)
        if (dynProbe2Diag.compareAndSet(false, true)) {
            Logger.i(
                "roam",
                "dyn probe2: outer=${outer.javaClass.name} builder=${builderCls.simpleName} " +
                    "getListList=$okGet builderClearList=$okClear builderAddAllList=$okAdd",
            )
        }
        if (!okGet || !okClear || !okAdd) return reply
        val getter = runCatching { pubMethod(outer.javaClass, "getListList") }.getOrNull()
            ?: return reply
        val filteredOuter = ProtoListFilter.refilterProtoList(
            outer, getter, "clearList", "addAllList",
        ) { shouldDrop(it) } ?: return reply
        // ★★ 2026-10-22 关键：`refilterProtoList` 返回的是**重建后的 DynamicList**…
        //    必须把它写回外层回包（`DynAllReply.setDynamicList(...)`），否则宿主拿到的仍是原列表…
        //    这里把「外层消息」整个换成过滤后的版本，再把外层写回回包…
        val replyBuilder = runCatching {
            pubMethod(reply.javaClass, "toBuilder")?.invoke(reply)!!
        }.getOrNull() ?: return reply
        val setter = runCatching {
            replyBuilder.javaClass.methods.firstOrNull {
                it.name == "setDynamicList" && it.parameterCount == 1 &&
                    it.parameterTypes[0].isInstance(filteredOuter)
            }
        }.getOrNull() ?: return reply
        val rebuilt = runCatching {
            setter.invoke(replyBuilder, filteredOuter)
            pubMethod(replyBuilder.javaClass, "build")?.invoke(replyBuilder)
        }.getOrNull() ?: return reply
        Logger.i("roam", "dyn reply rebuilt with filtered list")
        return rebuilt
    }


    /** 该类是否有该签名的方法（用于「能改才动手」的判断）…?*/
    private fun hasMethod(cls: Class<*>, name: String, vararg params: Class<*>): Boolean =
        runCatching { cls.getMethod(name, *params) }.isSuccess


    /**
     * 取用于区间判定的四个数值（顺序…[DynFilterPolicy.RANGE_KEYS] 一致）…*时长(… / 播放…/ 评论…/ 点赞…*…
     *
     * 来源（classes11 实测访问器）…
     * 时长、播放量在投稿卡 `moduleDynamic.dynArchive`（`MdlDynArchive#getDuration`(J) / `#getView`(I)）；
     * 评论数在 `moduleStat.reply`（`ModuleStat#getReply`(J)）；点赞数在 `moduleStat.like`（`getLike`(J)）…
     * 取不到的…null —…判定侧对 null 一律「不参与」（宁漏勿误杀）…
     */
    private fun dynFacts(item: Any): List<Long?> {
        var duration: Long? = null
        var view: Long? = null
        var reply: Long? = null
        var like: Long? = null
        runCatching {
            val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*>
                ?: return@runCatching
            for (mod in modules) {
                if (mod == null) continue
                if (duration == null || view == null) {
                    val hasDyn = runCatching {
                        pubMethod(mod.javaClass, "hasModuleDynamic")?.invoke(mod) == true
                    }.getOrDefault(false)
                    if (hasDyn) {
                        val dyn = runCatching { pubMethod(mod.javaClass, "getModuleDynamic")?.invoke(mod) }
                            .getOrNull()
                        val arch = dyn?.let {
                            runCatching {
                                if (pubMethod(it.javaClass, "hasDynArchive")?.invoke(it) == true) {
                                    pubMethod(it.javaClass, "getDynArchive")?.invoke(it)
                                } else {
                                    null
                                }
                            }.getOrNull()
                        }
                        if (arch != null) {
                            if (duration == null) {
                                duration = runCatching {
                                    (pubMethod(arch.javaClass, "getDuration")?.invoke(arch) as? Number)?.toLong()
                                }.getOrNull()
                            }
                            if (view == null) {
                                view = runCatching {
                                    (pubMethod(arch.javaClass, "getView")?.invoke(arch) as? Number)?.toLong()
                                }.getOrNull()
                            }
                        }
                    }
                }
                if (reply == null) {
                    val stat = runCatching {
                        if (pubMethod(mod.javaClass, "hasModuleStat")?.invoke(mod) == true) {
                            pubMethod(mod.javaClass, "getModuleStat")?.invoke(mod)
                        } else {
                            null
                        }
                    }.getOrNull()
                    if (stat != null) {
                        reply = runCatching {
                            (pubMethod(stat.javaClass, "getReply")?.invoke(stat) as? Number)?.toLong()
                        }.getOrNull()
                        like = runCatching {
                            (pubMethod(stat.javaClass, "getLike")?.invoke(stat) as? Number)?.toLong()
                        }.getOrNull()
                    }
                }
            }
        }
        return listOf(duration, view, reply, like)
    }


    /**
     * UP 主名：先…`extend.origName`（上…`DynListBase` 用的就是它），读不到再回…
     * `modules[].moduleAuthor.author.name`…
     *
     * …2026-10-22 真机反馈「UP主名设置了一个关键词但没生效」：7.4.0 …`extend.origName`
     *   在多数卡片上…*空串**（该字段只在"转发"场景被填），真正显示在卡片上的作者名…
     *   `moduleAuthor.author.name`。两条都读，任一命中即算…
     */
    private fun dynUserName(item: Any): String? {
        val fromExtend = runCatching {
            val extend = pubMethod(item.javaClass, "getExtend")?.invoke(item) ?: return@runCatching null
            (pubMethod(extend.javaClass, "getOrigName")?.invoke(extend) as? String)?.takeIf { it.isNotEmpty() }
        }.getOrNull()
        if (fromExtend != null) return fromExtend
        return runCatching {
            val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*>
                ?: return@runCatching null
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { pubMethod(mod.javaClass, "hasModuleAuthor")?.invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val author = runCatching { pubMethod(mod.javaClass, "getModuleAuthor")?.invoke(mod) }
                    .getOrNull() ?: continue
                val user = runCatching { pubMethod(author.javaClass, "getAuthor")?.invoke(author) }
                    .getOrNull() ?: continue
                val name = runCatching { pubMethod(user.javaClass, "getName")?.invoke(user) as? String }
                    .getOrNull()
                if (!name.isNullOrEmpty()) return@runCatching name
            }
            null
        }.getOrNull()
    }


    /** UP …?UID：`extend.uid` …?回落 `modules[].moduleAuthor.mid`（同 [dynUserName] 的理由）…?*/
    private fun dynUid(item: Any): Long? {
        val fromExtend = runCatching {
            val extend = pubMethod(item.javaClass, "getExtend")?.invoke(item) ?: return@runCatching null
            (pubMethod(extend.javaClass, "getUid")?.invoke(extend) as? Number)?.toLong()
        }.getOrNull()
        if (fromExtend != null && fromExtend > 0) return fromExtend
        return runCatching {
            val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*>
                ?: return@runCatching null
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { pubMethod(mod.javaClass, "hasModuleAuthor")?.invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val author = runCatching { pubMethod(mod.javaClass, "getModuleAuthor")?.invoke(mod) }
                    .getOrNull() ?: continue
                val mid = runCatching { (pubMethod(author.javaClass, "getMid")?.invoke(author) as? Number)?.toLong() }
                    .getOrNull()
                if (mid != null && mid > 0) return@runCatching mid
            }
            null
        }.getOrNull()
    }


    /**
     * 话题名（`modulesList` …`moduleTopic.name` 的第一个非空值）；取不到返回 null…
     * `modulesList.firstNotNullOfOrNull { if (it.hasModuleTopic()) it.moduleTopic.name else null }`…
     */
    private fun dynTopic(item: Any): String? = runCatching {
        val modules = pubMethod(item.javaClass, "getModulesList")?.invoke(item) as? List<*>
            ?: return@runCatching null
        for (mod in modules) {
            if (mod == null) continue
            val has = runCatching { pubMethod(mod.javaClass, "hasModuleTopic")?.invoke(mod) == true }
                .getOrDefault(false)
            if (!has) continue
            val topic = runCatching { pubMethod(mod.javaClass, "getModuleTopic")?.invoke(mod) }.getOrNull()
                ?: continue
            val name = runCatching { pubMethod(topic.javaClass, "getName")?.invoke(topic) as? String }
                .getOrNull()
            if (!name.isNullOrEmpty()) return@runCatching name
        }
        null
    }.getOrNull()


}
