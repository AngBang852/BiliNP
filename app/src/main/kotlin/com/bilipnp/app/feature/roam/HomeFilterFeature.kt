package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「首页 JSON 面」六项的装钩层（site 64/65/66），纯逻辑见 [HomeFilterPolicy]。
 *
 * 三个装钩点：
 * - site 64 `show.popular.v1.PopularMoss#list(PopularResultReq)`：热门四件（上游
 *   `PegasusPatch#getToRemovePopularIndexes` → `filterPopular`），后置按索引**倒序** `removeItems(int)`；
 * - site 65 `com.bilibili.pegasus.api.BaseTMApiParser#d(JSONObject)`：禁止自动刷新（上游
 *   `customPegasusConfig`），**前置**把入参 JSON 里 `"config"` 子对象的
 *   `autoRefreshTimeByActive` / `autoRefreshTimeByAppear` 改成 `-1L`；
 * - site 66 `fastjson`（`RecommendModeGuidanceConfig` → `null`）：钩面在
 *   [com.bilipnp.app.feature.adblock.JsonHookFeature] 的
 *   `JSON.parse/parseObject` 上（同一个钩，本类**不重复挂**），本类只提供
 *   [shouldDropJson] 判定并登记状态行。
 *
 * 口径：
 * 1. **不重复挂同一个钩**：site9（AdblockFeature）钩 `BaseTMApiParser` 的 `(JSONArray)->List`，
 *    site65 钩 `d(JSONObject)`，两者方法不同，互不冲突。
 * 2. 全程反射 + `PROTECTIVE`，任何一步失败都**不改回包**（宁漏勿误杀），并如实登记 reason。
 * 3. 诚实边界：禁止自动刷新只覆盖 **JSON 解析路径**（`BaseTMApiParser.d(JSONObject)`）。
 *    宿主走 brpc 时 `Config` 由 `PegasusFeedResponse.config` 承载，本模块未在 protobuf 面单独打点，
 *    这条在菜单小字与文档里如实写明。
 */
internal object HomeFilterFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val GATE_OFF = "master/roam feature off"

    /** 热门四件（site 64 要判定它们）。 */
    internal val POPULAR_KEYS = listOf(
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOP,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOPIC,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_UP,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_LIVE,
    )



    internal fun guidanceOn(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE)

    /** 本批三个 site 的**短**结论（同批次13 的理由：`HookRegistry.report()` 整行会被 Logger 降级）。 */
    private val statuses = linkedMapOf<Int, String>()

    /**
     * [com.bilipnp.app.feature.adblock.JsonHookFeature] 的 fastjson 钩面用它决定
     * 是否把整条结果丢成 `null`（等价上游 `JSONPatch.java:204` 的 `return null`）。
     */
    internal fun shouldDropJson(className: String?): Boolean {
        // ★ 2026-10-20：**不再把解析结果丢成 null**。
        // 真机事故：分区页加载失败排查时发现，返回 null 会让宿主那一页的数据链断掉（NPE/解析失败），
        // 而我们并不知道这个 JSON 类是不是只服务首页。这条改成只留痕、不改回包 —— 宁可少屏蔽一次引导弹窗。
        if (guidanceOn() && HomeFilterPolicy.shouldDropGuidance(className, true)) {
            Logger.i("roam", "guidance json seen (dropping disabled for safety)")
        }
        return false
    }

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        armPopular(xp, cl)
        armAutoRefresh(xp, cl)
        registerGuidance(cl)
        Logger.i(
            "roam",
            "home_json batch14: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site64 PopularMoss.list, 65 BaseTMApiParser.d, 66 fastjson guidance]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    // ---- site 64：热门四件 ----------------------------------------------------------

    private fun armPopular(xp: XposedInterface, cl: ClassLoader) {
        val site = HomeFilterPolicy.SITE_POPULAR
        val sig = HomeFilterPolicy.SIG_POPULAR
        if (!RoamFeature.enabled()) {
            register(site, sig, false, false, GATE_OFF)
            return
        }
        val filter = HomeFilterPolicy.filterOf()
        if (!filter.any) {
            register(
                site, sig, false, false,
                "热门四项全关：${POPULAR_KEYS.joinToString(" / ")}",
            )
            return
        }
        val method = resolveSync(cl, HomeFilterPolicy.POPULAR_MOSS, HomeFilterPolicy.POPULAR_LIST_METHOD)
        if (method == null) {
            register(site, sig, false, false, "${HomeFilterPolicy.POPULAR_MOSS}#list(1 参同步重载) not found")
            return
        }
        arm(xp, site, sig, method) { reply -> applyPopular(reply) }
    }

    /**
     * 上游 `getToRemovePopularIndexes` + `filterPopular`：逐卡抽事实 → 纯函数给倒序索引 → 逐个删。
     * `removeItems(int)` 按下标删，正序会错位，所以必须倒序。
     */
    private fun applyPopular(reply: Any?) {
        reply ?: return
        val items = (CompatReflect.callMethod(reply, HomeFilterPolicy.REPLY_GET_ITEMS) as? List<*>)
            ?.filterNotNull() ?: return
        if (items.isEmpty()) return
        val filter = HomeFilterPolicy.filterOf()
        if (!filter.any) return
        for (idx in HomeFilterPolicy.indexesToRemove(items.map { facts(it) }, filter)) {
            CompatReflect.invokeVoid(reply, HomeFilterPolicy.REPLY_REMOVE_ITEM, idx)
        }
    }

    /** 一次反射读全部事实，交给 [HomeFilterPolicy] 判（判定顺序与上游逐字一致）。 */
    private fun facts(card: Any?): HomeFilterPolicy.CardFacts {
        card ?: return HomeFilterPolicy.CardFacts(false, false, null, null)
        return HomeFilterPolicy.CardFacts(
            hasTopEntrance = bool(card, "hasPopularTopEntrance"),
            hasHotTopic = bool(card, "hasHotTopic"),
            rcmdGoto = goto(card, "hasRcmdOneItem", "getRcmdOneItem"),
            smallCoverGoto = goto(card, "hasSmallCoverV5", "getSmallCoverV5"),
        )
    }

    private fun bool(target: Any, hasGetter: String): Boolean =
        CompatReflect.callMethod(target, hasGetter) as? Boolean ?: false

    /** `has*() && get*().getBase().getCardGoto()`，任意一环失败返回 null（= 不匹配）。 */
    private fun goto(card: Any, hasGetter: String, getter: String): String? {
        if (!bool(card, hasGetter)) return null
        val item = CompatReflect.callMethod(card, getter) ?: return null
        val base = CompatReflect.callMethod(item, "getBase") ?: return null
        return CompatReflect.callMethod(base, "getCardGoto") as? String
    }

    // ---- site 65：禁止自动刷新 ------------------------------------------------------

    private fun armAutoRefresh(xp: XposedInterface, cl: ClassLoader) {
        val site = HomeFilterPolicy.SITE_AUTO_REFRESH
        val sig = HomeFilterPolicy.SIG_AUTO_REFRESH
        if (!RoamFeature.enabled()) {
            register(site, sig, false, false, GATE_OFF)
            return
        }
        if (!Prefs.bool(Prefs.K_ROAM_HOME_NO_AUTO_REFRESH)) {
            register(
                site, sig, false, false,
                "${Prefs.K_ROAM_HOME_NO_AUTO_REFRESH}=false（开关关闭，未装钩）",
            )
            return
        }
        val method = resolveJsonObjectParser(cl)
        if (method == null) {
            register(
                site, sig, false, false,
                "${HomeFilterPolicy.PARSER_CLASS}#${HomeFilterPolicy.PARSER_METHOD}(JSONObject) not found",
            )
            return
        }
        armBefore(xp, site, sig, method) { args -> applyAutoRefresh(args) }
    }

    /**
     * 上游 `customPegasusConfig(Config)` 的 JSON 等价做法：把 `"config"` 子对象的两个刷新时间写成 `-1L`。
     * 只认宿主自己那个 `Config` 类名（避免误伤其他模型的同名字段）。
     */
    private fun applyAutoRefresh(args: List<Any?>) {
        if (!Prefs.bool(Prefs.K_ROAM_HOME_NO_AUTO_REFRESH)) return
        val value = HomeFilterPolicy.disabledRefreshValue(true) ?: return
        val root = args.getOrNull(0) as? Map<*, *> ?: return
        val configJson = root[HomeFilterPolicy.JSON_CONFIG_KEY] as? MutableMap<*, *> ?: return
        // ★★ 2026-12-04 修（`roam.home.disable_auto_refresh` 从未生效的根因）：
        //   原实现是 `if (configJson.javaClass.name != HomeFilterPolicy.CONFIG_CLASS) return`。
        //   但本钩点挂在 `BaseTMApiParser#d(com.alibaba.fastjson.JSONObject)` 上，
        //   `root["config"]` 取出来的是 **fastjson JSONObject**（Map 实现），类名永远不等于
        //   宿主 bean 的 `com.bilibili.pegasus.api.modelv2.Config` ⇒ 判定恒为真、直接 return，
        //   一次都没改到过。现在改成结构判定：必须含这两个刷新键之一才动手
        //   （写错键名最多多改一个未知字段，不会误伤别的模型）。
        //   注：该开关的菜单行已移除，只能通过配置导入 / `bilipnp-reset.txt` 开启。
        if (!configJson.containsKey(HomeFilterPolicy.FIELD_REFRESH_ACTIVE) &&
            !configJson.containsKey(HomeFilterPolicy.FIELD_REFRESH_APPEAR)
        ) {
            return
        }
        @Suppress("UNCHECKED_CAST")
        val mutable = configJson as MutableMap<String, Any?>
        mutable[HomeFilterPolicy.FIELD_REFRESH_ACTIVE] = value
        mutable[HomeFilterPolicy.FIELD_REFRESH_APPEAR] = value
    }

    /** `BaseTMApiParser` 里参数类型是 `com.alibaba.fastjson.JSONObject` 的单参方法（7.4.0 是 `d`）。 */
    private fun resolveJsonObjectParser(cl: ClassLoader): Method? {
        val cls = runCatching { Class.forName(HomeFilterPolicy.PARSER_CLASS, false, cl) }.getOrNull()
            ?: return null
        return cls.methods.firstOrNull {
            it.name == HomeFilterPolicy.PARSER_METHOD &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].name == "com.alibaba.fastjson.JSONObject"
        }
    }

    // ---- site 66：屏蔽个性化推荐指引（钩面在 JsonHookFeature） ------------------------

    private fun registerGuidance(cl: ClassLoader) {
        if (!RoamFeature.enabled()) {
            Logger.i("roam", "home_guidance: gate off（不登记，钩面在 JsonHookFeature）")
            return
        }
        val cls = runCatching { Class.forName(HomeFilterPolicy.GUIDANCE_CLASS, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.i("roam", "home_guidance: ${HomeFilterPolicy.GUIDANCE_CLASS} not found")
            return
        }
        val on = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE)
        // ★★ 2026-12-04 修：这里原来调 `register(SITE_GUIDANCE, SIG_GUIDANCE, …)`，
        //   而 `JsonHookFeature`（真正挂钩面的地方）对**同一对 site/sig** 也登记了一次
        //   ⇒ 同一个 hook id 被登记两遍，每次启动刷一条
        //   `DUPLICATE hook id=roam.66`，第二次登记被丢弃。
        //   登记归 JsonHookFeature，这里只留状态日志。
        Logger.i(
            "roam",
            "home_guidance: host=${cls.simpleName} on=$on（登记由 JsonHookFeature 完成）",
        )
    }

    // ---- 公共 ---------------------------------------------------------------------

    /** 只认「1 个参数 + 返回非 void」的同步重载；异步那条是 2 参 (Req, Handler)。 */
    private fun resolveSync(cl: ClassLoader, mossName: String, methodName: String): Method? {
        val cls = runCatching { Class.forName(mossName, false, cl) }.getOrNull() ?: return null
        return cls.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 1 && !it.returnType.isPrimitive
        }
    }

    /** 后置改写：先 `proceed()`，再动回包（不阻止原实现执行）。 */
    private fun arm(xp: XposedInterface, site: Int, sig: String, method: Method, body: (Any?) -> Unit) {
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    val reply = chain.proceed()
                    // 任何一步反射失败都保持原样（宁漏勿误杀）
                    runCatching { body(reply) }
                    reply
                }
        }.exceptionOrNull()
        reportArm(site, sig, method, failure)
    }

    /** 前置改写：先动入参，再 `proceed()`。 */
    private fun armBefore(
        xp: XposedInterface,
        site: Int,
        sig: String,
        method: Method,
        body: (List<Any?>) -> Unit,
    ) {
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    runCatching { body(chain.args) }
                    chain.proceed()
                }
        }.exceptionOrNull()
        reportArm(site, sig, method, failure)
    }

    private fun reportArm(site: Int, sig: String, method: Method, failure: Throwable?) {
        val armed = failure == null
        register(
            site, sig, true, armed,
            if (armed) {
                "armed on ${method.declaringClass.name}#${method.name}"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}: ${failure?.message}"
            },
        )
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, site, sig, resolved, armed, reason)
        statuses[site] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
