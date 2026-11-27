package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 首页 tab 注入：钩 `tv.danmaku.bili.ui.main2.resource.a#k(MainResourceManager$TabResponse)`（after），
 * 把「追番/影视/韩综」的其它地区入口补进 `tabData.tab`。
 *
 * 取证：`D:\bilinp_tmp\smali9\tv\danmaku\bili\ui\main2\resource\MainResourceManager.smali:463`
 * 是响应到达后的第一处静态调用（`a;->k(TabResponse)Z`），`TabData.tab` 与 `Tab` 的字段名与上游完全同名同型。
 */
internal object TabInjectFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 40
    internal const val SIG = TabInjectPolicy.SIG

    internal fun addBangumiOn(): Boolean = Prefs.bool(Prefs.K_ROAM_ADD_BANGUMI)
    internal fun addMovieOn(): Boolean = Prefs.bool(Prefs.K_ROAM_ADD_MOVIE)
    internal fun addKoreaOn(): Boolean = Prefs.bool(Prefs.K_ROAM_ADD_KOREA)

    internal fun anyOn(): Boolean = addBangumiOn() || addMovieOn() || addKoreaOn()

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !anyOn()) {
            HookRegistry.register(
                F, SITE, SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off or add_bangumi/add_movie/add_korea all off (gate)",
            )
            return
        }

        val hostClass = runCatching { Class.forName(TabInjectPolicy.HOST_HOOK_CLASS, false, cl) }.getOrNull()
        val method = hostClass?.declaredMethods?.firstOrNull {
            it.name == TabInjectPolicy.HOST_HOOK_METHOD && it.parameterCount == 1
        }
        if (hostClass == null || method == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "resource.a#k(TabResponse) not found")
            Logger.i("roam", HookRegistry.report())
            return
        }

        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    val response = chain.args.getOrNull(0)
                    if (response != null) {
                        runCatching { inject(response, cl) }
                            .onFailure { Logger.w("roam", "add_home_tabs failed: ${it.javaClass.simpleName}: ${it.message}") }
                    }
                    result
                }
        }.isSuccess

        HookRegistry.register(
            F, SITE, SIG,
            resolved = true, armed = armed,
            reason = if (armed) "append other-region tabs into tabData.tab" else "hook() rejected by framework",
        )
        Logger.i("roam", "add_home_tabs on=${anyOn()} armed=$armed")
        Logger.i("roam", HookRegistry.report())
    }

    /** 反射补 tab：字段都是 public，构造器是包级私有（`<init>()V`）故需 setAccessible。 */
    /**
     * **早期钩点版**注入（2026-10-20）：宿主 tab 数据在 `Application.onCreate` 之前就装配完，
     * 旧的 `a#k` 钩子（site40）真机上一次都不触发 ⇒ 改由 `BottomBarFeature` 的解析出口调用本函数。
     *
     * 与 [inject] 的差别：这里直接拿到 `tabData` 对象（不是整个 response），并复用同一套
     * [TabInjectPolicy.desiredTabs] / [missingTabs] / 字段名，行为一致。
     */
    internal fun injectIntoTabData(tabData: Any) {
        if (!anyOn()) return
        @Suppress("UNCHECKED_CAST")
        val tabList = fieldValue(tabData, TabInjectPolicy.FIELD_TAB) as? MutableList<Any?> ?: return
        val existing = tabList.mapNotNull { t ->
            if (t == null) null else fieldValue(t, TabInjectPolicy.FIELD_TAB_ID) as? String
        }
        val wanted = TabInjectPolicy.desiredTabs(addBangumiOn(), addMovieOn(), addKoreaOn())
        val missing = TabInjectPolicy.missingTabs(existing, wanted)
        if (missing.isEmpty()) return
        val tabCls = runCatching {
            Class.forName(TabInjectPolicy.HOST_TAB, false, tabData.javaClass.classLoader)
        }.getOrNull() ?: return
        val ctor = runCatching { tabCls.getDeclaredConstructor().apply { isAccessible = true } }.getOrNull()
            ?: return
        var added = 0
        for (spec in missing) {
            runCatching {
                val tab = ctor.newInstance()
                setField(tab, TabInjectPolicy.FIELD_TAB_ID, spec.tabId)
                setField(tab, TabInjectPolicy.FIELD_NAME, spec.name)
                setField(tab, TabInjectPolicy.FIELD_URI, spec.uri)
                setField(tab, TabInjectPolicy.FIELD_REPORT_ID, spec.reportId)
                setField(tab, TabInjectPolicy.FIELD_POS, spec.pos)
                if (tabList.add(tab)) added++
            }
        }
        Logger.i("roam", "tab_inject added=$added total=${tabList.size}")
    }

    /**
     * **隐藏游戏中心**：从 `tabData.top` 移除游戏中心入口（上游 `purify_game && hidden`）。
     * 与 `JsonHookFeature.isGameCenterTab` 同一判据（uri 前缀 `bilibili://game_center/home`）。
     */
    /** 顶部入口清单一/结果是否已留痕。 */
    private val gameLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    internal fun purifyGameTabData(tabData: Any) {
        if (!Prefs.bool(Prefs.K_ADBLOCK_PURIFY_GAME, false)) return
        // ★ 2026-10-20：**不再挂「启用隐藏功能」总闸**（用户要求这两项直接生效）。
        // 原因：总闸的 UI 早已按用户指令整组删除，键 `roam.hidden` 默认 false ⇒ 门控恒不成立，
        // 「隐藏游戏中心」变成一个拨了没用的开关（真机日志里从来没有 purify_game removed=…）。
        // 上游是 `purify_game && hidden`，本模块**有意偏离**并在文档里写明。
        @Suppress("UNCHECKED_CAST")
        val top = fieldValue(tabData, TabInjectPolicy.FIELD_TOP) as? MutableList<Any?> ?: return
        var removed = 0
        for (i in top.indices.reversed()) {
            val item = top.getOrNull(i) ?: continue
            val uri = fieldValue(item, TabInjectPolicy.FIELD_URI) as? String ?: continue
            if (uri.startsWith("bilibili://game_center/home")) {
                if (top.remove(item)) removed++
            }
        }
        // 一次性留痕：把顶部入口清单（名字|uri）与结果都打出来，便于确认游戏中心到底在不在这一层。
        if (gameLogged.compareAndSet(false, true)) {
            val dump = top.take(10).filterNotNull().joinToString(" , ") { t ->
                val n = fieldValue(t, TabInjectPolicy.FIELD_NAME) as? String ?: ""
                val u = fieldValue(t, TabInjectPolicy.FIELD_URI) as? String ?: ""
                "$n|$u"
            }
            Logger.i("roam", "purify_game removed=$removed rest=${top.size} top=[$dump]")
        }
    }
    private fun inject(response: Any, cl: ClassLoader) {
        val tabData = fieldValue(response, TabInjectPolicy.FIELD_TAB_DATA) ?: return
        @Suppress("UNCHECKED_CAST")
        val tabList = fieldValue(tabData, TabInjectPolicy.FIELD_TAB) as? MutableList<Any?> ?: return

        val existing = tabList.mapNotNull { t ->
            if (t == null) null else fieldValue(t, TabInjectPolicy.FIELD_TAB_ID) as? String
        }
        val wanted = TabInjectPolicy.desiredTabs(addBangumiOn(), addMovieOn(), addKoreaOn())
        val missing = TabInjectPolicy.missingTabs(existing, wanted)
        if (missing.isEmpty()) {
            Logger.d("roam", TabInjectPolicy.describe(wanted.size, 0))
            return
        }

        val tabCls = runCatching { Class.forName(TabInjectPolicy.HOST_TAB, false, cl) }.getOrNull() ?: return
        val ctor = tabCls.getDeclaredConstructor().apply { isAccessible = true }
        var added = 0
        for (spec in missing) {
            val tab = ctor.newInstance()
            setField(tab, TabInjectPolicy.FIELD_TAB_ID, spec.tabId)
            setField(tab, TabInjectPolicy.FIELD_NAME, spec.name)
            setField(tab, TabInjectPolicy.FIELD_URI, spec.uri)
            setField(tab, TabInjectPolicy.FIELD_REPORT_ID, spec.reportId)
            setField(tab, TabInjectPolicy.FIELD_POS, spec.pos)
            if (tabList.add(tab)) added++
        }
        Logger.i("roam", TabInjectPolicy.describe(wanted.size, added))
    }

    private fun fieldValue(target: Any, name: String): Any? = runCatching {
        target.javaClass.getField(name).get(target)
    }.getOrNull()

    private fun setField(target: Any, name: String, value: Any?) {
        runCatching { target.javaClass.getField(name).set(target, value) }
            .onFailure { Logger.w("roam", "add_home_tabs set $name failed: ${it.message}") }
    }
}
