package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoBridge
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批次8 · A 区「开启其它地区番剧搜索 / 影剧搜索」的运行期半边（site 57）。
 *
 * ## 干了什么
 * 钩 `SearchMoss#searchByType(SearchByTypeRequest, MossResponseHandler)` 与
 * `#searchAll(SearchAllRequest, MossResponseHandler)`（7.4.0 里这两个 void+回调变体是唯一被
 * `SearchMossKtxKt;->suspendSearchByType/suspendSearchAll` 调用的形态）：
 *
 * 1. 从请求里读 `type`（区域码）与 `keyword`、页大小；
 * 2. `type` 命中 [ParseRequestPolicy.TYPE_MAP] 且对应开关开、该区填了服务器 ⇒ **接管**；
 * 3. 起后台线程向用户填的解析服务器发一次 GET（契约见 [ParseRequestPolicy]）；
 * 4. 用 [ProtoBridge] 把返回的 JSON 按字段名装进 `SearchByTypeResponse` / `SearchAllResponse`；
 * 5. 把结果 `onNext(reply)` + `onCompleted()` 喂给宿主回调，**并且不调 `chain.proceed()`**
 *    —— 宿主的原请求（在本区本来搜不到东西）不再发出，这与上游 `M0.java` case 8 的
 *    `setResult(null)` + `N0.java:401-402` 完全同构。
 *
 * ## 失败时的行为（刻意选择，不是遗漏）
 * 服务器不可达/返回非法 JSON/字段全对不上 ⇒ 交付一个**空的**响应（`pages=0`、无 items）并
 * `onCompleted()`。理由：接管之后宿主的原请求已经被跳过，没有「回退到宿主」这条路径；
 * 与其把异常抛进宿主搜索链路，不如让它等价于「这一区没有结果」，与不开本功能时的观感一致。
 * 具体原因写在日志里，菜单摘要会显示最近一次失败原因。
 *
 * ## 线程
 * 网络在后台线程，回调在主线程外（宿主回调本身允许从任意线程进入 —— 上游同样是从网络线程
 * 直接调 `onNext`）。
 */
internal object SearchAreaFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = ParseRequestPolicy.SITE

    private const val MOSS_CLASS = "com.bapis.bilibili.polymer.app.search.v1.SearchMoss"
    private const val BY_TYPE_REQ = "com.bapis.bilibili.polymer.app.search.v1.SearchByTypeRequest"
    private const val ALL_REQ = "com.bapis.bilibili.polymer.app.search.v1.SearchAllRequest"
    private const val BY_TYPE_RESP = "com.bapis.bilibili.polymer.app.search.v1.SearchByTypeResponse"
    private const val ALL_RESP = "com.bapis.bilibili.polymer.app.search.v1.SearchAllResponse"
    private const val ITEM_CLASS = "com.bapis.bilibili.polymer.app.search.v1.Item"
    private const val HANDLER_CLASS = "com.bilibili.lib.moss.api.MossResponseHandler"

    private const val METHOD_BY_TYPE = "searchByType"
    private const val METHOD_ALL = "searchAll"

    private const val GATE_OFF = "search area: gate off (roam master/feature, both switches or hidden)"
    private const val CLASS_MISSING = "search area: SearchMoss not found"

    /** 菜单里那条状态行的标题。 */
    const val TITLE_FOR_MENU = "其它地区搜索状态"

    /** 最近一次结果（只用于菜单摘要，不含关键词/uid 等用户数据）。 */
    @Volatile
    private var lastNote: String = ""

    private val inFlight = AtomicBoolean(false)

    fun bangumiOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SEARCH_AREA_BANGUMI)

    fun movieOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SEARCH_AREA_MOVIE)

    fun hiddenOn(): Boolean = Prefs.bool(Prefs.K_ROAM_HIDDEN)

    private fun serverOf(area: String): String? =
        UnlockAction.serverKeyOf(area)?.let { Prefs.string(it) }

    private fun servers(): Map<String, String?> = UnlockPolicy.AREAS.associateWith { serverOf(it) }

    fun enabled(): Boolean =
        RoamFeature.enabled() && hiddenOn() && (bangumiOn() || movieOn()) &&
            servers().any { !ParseRequestPolicy.baseOf(it.value).isNullOrEmpty() }

    fun summary(): String {
        val base = ParseRequestPolicy.describe(bangumiOn(), movieOn(), hiddenOn(), servers())
        val note = lastNote
        return if (note.isEmpty()) base else "$base · $note"
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val moss = runCatching { Class.forName(MOSS_CLASS, false, cl) }.getOrNull()
        if (!enabled()) {
            for (sig in ParseRequestPolicy.ALL_SIGS) register(sig, resolved = true, armed = false, reason = GATE_OFF)
            Logger.i("roam", HookRegistry.report())
            return
        }
        if (moss == null) {
            for (sig in ParseRequestPolicy.ALL_SIGS) register(sig, resolved = false, armed = false, reason = CLASS_MISSING)
            Logger.i("roam", HookRegistry.report())
            return
        }

        arm(xp, moss, METHOD_BY_TYPE, BY_TYPE_REQ, BY_TYPE_RESP, ParseRequestPolicy.SIG_SEARCH_BY_TYPE, byType = true)
        arm(xp, moss, METHOD_ALL, ALL_REQ, ALL_RESP, ParseRequestPolicy.SIG_SEARCH_ALL, byType = false)
        Logger.i("roam", HookRegistry.report())
    }

    private fun arm(
        xp: XposedInterface,
        moss: Class<*>,
        methodName: String,
        reqClass: String,
        respClass: String,
        sig: String,
        byType: Boolean,
    ) {
        val method = moss.declaredMethods.firstOrNull { m ->
            m.name == methodName &&
                m.parameterCount == 2 &&
                m.parameterTypes[0].name == reqClass &&
                m.parameterTypes[1].name == HANDLER_CLASS &&
                m.returnType == Void.TYPE
        }
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "$methodName(${reqClass.substringAfterLast('.')}, handler) not found")
            return
        }
        var armed = false
        var failure: Throwable? = null
        runCatching {
            method.isAccessible = true
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val handler = chain.getArg(1)
                    val plan = plan(req, byType)
                    if (plan == null || handler == null) {
                        chain.proceed()
                    } else {
                        dispatch(plan, handler, respClass)
                        // 跳过宿主请求：本区在宿主侧本来搜不到结果
                        null
                    }
                }
            armed = true
        }.onFailure { failure = it }
        register(
            sig,
            resolved = true,
            armed = armed,
            reason = if (armed) {
                "armed on SearchMoss#$methodName (request rerouted to the user's parse server)"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** 一次接管计划：目标 URL + 区域信息（不含关键词，日志只记区域）。 */
    private class Plan(val url: String, val area: String, val respClass: String)

    private fun plan(req: Any?, byType: Boolean): Plan? {
        req ?: return null
        val type = (CompatReflect.callMethod(req, "getType") as? Int) ?: return null
        val at = ParseRequestPolicy.areaTypeOf(type) ?: return null
        if (!ParseRequestPolicy.kindEnabled(at.kind, bangumiOn(), movieOn())) return null
        if (!hiddenOn()) return null
        val server = serverOf(at.area)
        if (!ParseRequestPolicy.shouldHandle(type, bangumiOn(), movieOn(), hiddenOn(), server)) return null
        val upstreamType = ParseRequestPolicy.upstreamTypeOf(at.kind) ?: return null
        val keyword = (CompatReflect.callMethod(req, "getKeyword") as? String).orEmpty()
        val pageSize = pageSizeOf(req)
        val params = ArrayList<Pair<String, String>>()
        if (keyword.isNotEmpty()) params += "keyword" to keyword
        params += "pn" to ParseRequestPolicy.pnOf()
        params += "ps" to ParseRequestPolicy.psOf(pageSize)
        val accessKey = Prefs.string(Prefs.K_ROAM_ACCESS_KEY)
        if (accessKey.isNotEmpty()) params += "access_key" to accessKey
        val url = ParseRequestPolicy.searchUrl(server, at.area, upstreamType, params) ?: return null
        return Plan(url, at.area, if (byType) BY_TYPE_RESP else ALL_RESP)
    }

    private fun pageSizeOf(req: Any): Int? {
        val pagination = CompatReflect.callMethod(req, "getPagination") ?: return null
        return CompatReflect.callMethod(pagination, "getPageSize") as? Int
    }

    private fun dispatch(plan: Plan, handler: Any, respClass: String) {
        if (!inFlight.compareAndSet(false, true)) {
            Logger.d("roam", "search_area: another request is in flight, skip area=${plan.area}")
            return
        }
        Thread({
            try {
                runRequest(plan, handler, respClass)
            } catch (t: Throwable) {
                Logger.w("roam", "search_area: ${t.javaClass.simpleName}")
                deliverEmpty(handler, respClass, plan)
            } finally {
                inFlight.set(false)
            }
        }, "bilipnp-search-area").start()
    }

    private fun runRequest(plan: Plan, handler: Any, respClass: String) {
        val body = HttpText.getText(plan.url)
        if (body == null) {
            lastNote = "上次请求失败（${plan.area}，服务器不可达或超时）"
            Logger.w("roam", "search_area: empty body area=${plan.area}")
            deliverEmpty(handler, respClass, plan)
            return
        }
        val rewritten = ParseRequestPolicy.rewriteLinks(body) ?: body
        val root = runCatching { JSONObject(rewritten) }.getOrNull()
        val data = root?.optJSONObject("data") ?: root
        if (data == null) {
            lastNote = "上次响应不是 JSON（${plan.area}）"
            Logger.w("roam", "search_area: response is not json area=${plan.area}")
            deliverEmpty(handler, respClass, plan)
            return
        }
        val items = data.optJSONArray("items")
        val pages = pagesOf(data)
        val reply = buildReply(respClass, data, items, pages)
        if (reply == null) {
            lastNote = "上次响应无法装进宿主结构（${plan.area}）"
            Logger.w("roam", "search_area: reply build failed area=${plan.area}")
            deliverEmpty(handler, respClass, plan)
            return
        }
        val count = items?.length() ?: 0
        lastNote = "上次成功：${plan.area} $count 条"
        Logger.i("roam", "search_area: delivered area=${plan.area} items=$count pages=$pages")
        CompatReflect.invokeVoid(handler, "onNext", reply)
        CompatReflect.invokeVoid(handler, "onCompleted")
    }

    private fun pagesOf(data: JSONObject): Int {
        val pages = data.optInt("pages", -1)
        if (pages >= 0) return pages
        val numPages = data.optInt("numPages", -1)
        return if (numPages >= 0) numPages else 0
    }

    private fun buildReply(respClass: String, data: JSONObject, items: JSONArray?, pages: Int): Any? {
        val clazz = runCatching { Class.forName(respClass, false, javaClass.classLoader) }.getOrNull() ?: return null
        val builder = CompatReflect.callStatic(clazz, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "setPages", pages)
        val keyword = data.optString("keyword", "")
        if (keyword.isNotEmpty()) CompatReflect.callMethod(builder, "setKeyword", keyword)
        val itemClass = runCatching { Class.forName(ITEM_CLASS, false, javaClass.classLoader) }.getOrNull()
        if (items != null && itemClass != null) {
            val add = methodWithParam(builder.javaClass, "addItems", itemClass)
            if (add != null) {
                var ok = 0
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val item = ProtoBridge.buildFromJson(itemClass, obj) ?: continue
                    if (runCatching { add.invoke(builder, item); true }.getOrDefault(false)) ok++
                }
                Logger.d("roam", "search_area: mapped $ok/${items.length()} items")
            }
        }
        return CompatReflect.callMethod(builder, "build")
    }

    private fun deliverEmpty(handler: Any, respClass: String, plan: Plan) {
        val empty = buildReply(respClass, JSONObject(), null, 0)
        if (empty != null) CompatReflect.invokeVoid(handler, "onNext", empty)
        CompatReflect.invokeVoid(handler, "onCompleted")
        Logger.d("roam", "search_area: delivered empty area=${plan.area}")
    }

    /** 按**参数类型**挑重载（`addItems` 有 `Item` 与 `Item$Builder` 两个单参重载）。 */
    private fun methodWithParam(clazz: Class<*>, name: String, paramType: Class<*>): Method? {
        var cur: Class<*>? = clazz
        var guard = 0
        while (cur != null && guard++ < 12) {
            cur.declaredMethods.firstOrNull { m ->
                m.name == name && m.parameterCount == 1 && m.parameterTypes[0] == paramType
            }?.let { return it }
            cur = cur.superclass
        }
        return null
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, sig, resolved = resolved, armed = armed, reason = reason)
    }
}
