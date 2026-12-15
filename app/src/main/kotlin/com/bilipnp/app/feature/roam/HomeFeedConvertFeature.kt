package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首页 feed 过滤的**真正着力点**：pegasus 解析器的 `convert(Object)` 出口（site136）。
 *
 * ## 依据：老漫游（BiliRoaming）就是这么做的
 *
 * `jadx-biliroaming\sources\biliroaming\Pd.java:506` 起，`startHook: Pegasus` 之后它对
 * **两个** 解析器类的 **`convert(Object)`** 各挂了一个 `Od` 回调：
 * ```
 * D8 d8D = AbstractC0425t8.d(new Object[]{Object.class});
 * d8D.a(new Od(this, 0));
 * AbstractC0550z1.P(cls, "convert", ...);      // cls = R.a()  → JSON 面
 * d8D2.a(new Od(this, 1));
 * AbstractC0550z1.P(cls2, "convert", ...);     // cls2 = i1.a() → protobuf 面
 * ```
 * 也就是**逐条 item 在转换出口判定，命中就返回 null 丢弃**——不是按整列表过滤。
 *
 * ## 7.4.0 的对应锚点（`smali4\com\bilibili\pegasus\api\`）
 *
 * 这些类都有同一个 bridge 方法：
 * ```
 * .method public bridge synthetic convert(Ljava/lang/Object;)Ljava/lang/Object;
 * ```
 * 实测在位：`b0` / `c0` / `e` / `h` / `BaseListApiParser` / `TMChannelInfoParser(V2)` 等。
 * 本类对**全部**这些类挂同一个回调（老漫游是精确挑两个，但它的版本号表我们拿不到，
 * 全挂 + 首条日志标明命中类，比赌一个更稳）。
 *
 * ## 纪律
 *
 * - 命中后返回 `null` ⇒ 该条被丢弃（宿主自己会跳过 null，与老漫游一致）；
 * - 只有配置非空（[HomeFilterConfig.isConfigured]）才判定，否则只做一次类名留痕；
 * - 异常一律放行原对象；
 * - 首条丢弃/首条命中各记一行日志，便于真机判断是哪条路在起作用。
 */
internal object HomeFeedConvertFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 136
    internal const val SIG = "roam.home_filter(pegasus convert)"

    /** 7.4.0 全部 pegasus 解析器（`convert(Object)` 在位），逐个尝试挂。 */
    private val CANDIDATES = listOf(
        "com.bilibili.pegasus.api.b0",
        "com.bilibili.pegasus.api.c0",
        "com.bilibili.pegasus.api.e",
        "com.bilibili.pegasus.api.h",
        "com.bilibili.pegasus.api.BaseListApiParser",
        "com.bilibili.pegasus.api.TMChannelInfoParser",
        "com.bilibili.pegasus.api.TMChannelInfoParserV2",
    )

    /** 首条信封过滤留痕。 */
    private val firstEnvelope = AtomicBoolean(false)
    /** 首条转换留痕（与配置无关，用来确认钩子真的被调用）。 */
    private val firstCall = AtomicBoolean(false)
    private val firstSeen = AtomicBoolean(false)
    private val firstDrop = AtomicBoolean(false)

    /**
     * 信封对象（`GeneralResponse`）就地过滤：取 `data` → 找它上面的条目 List → 逐条判定 → 移除命中项。
     *
     * 这是真机证据逼出来的形态：`b0.convert(Object)` 返回的是 `GeneralResponse`，不是条目本身，
     * 所以「在 convert 出口按 item 判定」这个老漫游式思路必须落到信封内部的那张列表上。
     */
    private fun filterEnvelope(
        envelope: Any,
        config: HomeCardFilter.Config,
        regexes: HomeCardFilter.CompiledRegexes,
        parser: String,
    ) {
        // 信封只有**公有字段** `data`（`smali4\com\bilibili\okretro\GeneralResponse.smali`：
        // `.field public data:Ljava/lang/Object;`，没有任何 getter）⇒ 先试 getter，再读字段。
        val data = callOrNull(envelope, "getData") ?: fieldOrNull(envelope, "data") ?: run {
            if (firstEnvelope.compareAndSet(false, true)) {
                Logger.i("roam", "feed_convert envelope no data: ${envelope.javaClass.name} via $parser")
            }
            return
        }
        val list = findList(data) ?: run {
            if (firstEnvelope.compareAndSet(false, true)) {
                Logger.i(
                    "roam",
                    "feed_convert no list: data=${data.javaClass.name} lists=${listCandidates(data)} via $parser",
                )
            }
            return
        }
        var dropped = 0
        var scanned = 0
        for (i in list.indices.reversed()) {
            val item = list.getOrNull(i) ?: continue
            scanned++
            val facts = HomeFeedFilterFeature.factsOf(item)
            if (HomeCardFilter.shouldFilter(facts, config, regexes)) {
                runCatching { list.removeAt(i) }.onSuccess { dropped++ }
            }
        }
        if (firstEnvelope.compareAndSet(false, true)) {
            Logger.i(
                "roam",
                "feed_convert envelope scanned=$scanned dropped=$dropped data=${data.javaClass.name} via $parser",
            )
        }
    }

    /**
     * 在对象上找条目列表。**先字段、后方法**——真机取证：
     * `com.bilibili.pegasus.api.modelv2.PegasusFeedResponse` 只有
     * `.field public items:Ljava/util/ArrayList;`，没有任何 getter
     * （我们的诊断日志 `no list: … lists=` 为空就是这个原因）。
     */
    private fun findList(target: Any): MutableList<Any?>? {
        // ① 常见字段名
        for (n in listOf("items", "item", "itemList", "cards", "cardList", "list")) {
            val v = fieldOrNull(target, n) ?: continue
            @Suppress("UNCHECKED_CAST")
            (v as? MutableList<Any?>)?.let { return it }
        }
        // ② 任意公有 List 字段
        for (f in target.javaClass.fields) {
            if (!java.util.List::class.java.isAssignableFrom(f.type)) continue
            val v = runCatching { f.get(target) }.getOrNull() ?: continue
            @Suppress("UNCHECKED_CAST")
            (v as? MutableList<Any?>)?.let { return it }
        }
        // ③ getter 兜底
        for (n in listOf("getItems", "getItemList", "getItemsList", "getCardList", "getCards")) {
            val v = callOrNull(target, n) ?: continue
            @Suppress("UNCHECKED_CAST")
            (v as? MutableList<Any?>)?.let { return it }
        }
        for (m in target.javaClass.methods) {
            if (m.parameterCount != 0) continue
            if (!java.util.List::class.java.isAssignableFrom(m.returnType)) continue
            val v = runCatching { m.invoke(target) }.getOrNull() ?: continue
            @Suppress("UNCHECKED_CAST")
            (v as? MutableList<Any?>)?.let { return it }
        }
        return null
    }

    private fun fieldOrNull(target: Any, field: String): Any? =
        runCatching { target.javaClass.getField(field).get(target) }.getOrNull()

    /** 诊断用：data 上「无参且返回 List」的方法名（只记名字，不记数据）。 */
    private fun listCandidates(target: Any): String =
        target.javaClass.methods
            .filter { it.parameterCount == 0 && java.util.List::class.java.isAssignableFrom(it.returnType) }
            .take(8)
            .joinToString(",") { it.name }
    private fun callOrNull(target: Any, method: String): Any? =
        runCatching { target.javaClass.getMethod(method).invoke(target) }.getOrNull()
    internal fun install(xp: IHookBridge, cl: ClassLoader, appContext: Context) {
        var armed = 0
        var resolved = 0
        for (name in CANDIDATES) {
            val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
            resolved++
            val m = runCatching {
                cls.declaredMethods.firstOrNull {
                    it.name == "convert" && it.parameterCount == 1 && it.parameterTypes[0] == Any::class.java
                }
            }.getOrNull() ?: continue
            m.isAccessible = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG/$name"))
                    .intercept { chain ->
                        val out = chain.proceed()
                        if (out == null) return@intercept out
                        // 无条件首条留痕：证明这些解析器真的被宿主调用（与配置无关）。
                        if (firstCall.compareAndSet(false, true)) {
                            Logger.i("roam", "feed_convert first call: ${out.javaClass.name} via $name")
                        }
                        // ★ 2026-12-14 性能：read + compileRegexes 改成按代次缓存的快照
                        //   （原来每次调用重读 20+ SP 键 + 重编正则，实测单次 13~15ms）。
                        val snapshot = HomeFilterConfig.readCached(appContext)
                        val config = snapshot.config
                        if (!HomeFilterConfig.isConfigured(config)) {
                            if (firstSeen.compareAndSet(false, true)) {
                                Logger.i("roam", "feed_convert seen: ${out.javaClass.name} (no config, pass-through)")
                            }
                            return@intercept out
                        }
                        // ① 结果本身若就是一条 item（有 cardGoto/cardType），按 item 判。
                        val regexes = snapshot.regexes
                        val facts = HomeFeedFilterFeature.factsOf(out)
                        if (facts.cardGoto != null || facts.cardType != null || facts.goTo != null) {
                            if (HomeCardFilter.shouldFilter(facts, config, regexes)) {
                                if (firstDrop.compareAndSet(false, true)) {
                                    Logger.i("roam", "feed_convert drop item: ${out.javaClass.name} via $name")
                                }
                                return@intercept null
                            }
                            return@intercept out
                        }
                        // ② 真机实测结果是 `com.bilibili.okretro.GeneralResponse` 这类**信封**：
                        //    真正的条目在 `getData()` 里的某个 List 上 ⇒ 就地过滤那个列表。
                        filterEnvelope(out, config, regexes, name)
                        out
                    }
                armed++
            }
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = resolved > 0, armed = armed > 0,
            reason = if (armed > 0) "feed item filter at pegasus convert(Object) — $armed/${CANDIDATES.size} parsers"
            else "no pegasus parser convert(Object) found (resolved=$resolved)",
        )
        Logger.i("roam", "feed_convert armed=$armed resolved=$resolved site=$SITE")
    }
}
