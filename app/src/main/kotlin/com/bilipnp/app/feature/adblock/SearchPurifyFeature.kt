package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy

/**
 * 菜单项「按类型净化搜索结果」（上游 `Settings.FilterSearchType` + `SearchAll`）的装钩层。
 *
 * **为什么这次可以直接钩数据面**（与 [TopActivityFeature] 的取舍相反）：
 * `dxq.py method 'Lcom/bapis/bilibili/polymer/app/search/v1/SearchMoss;'` 实测返回
 * ```
 * searchAll(Lcom/bapis/bilibili/polymer/app/search/v1/SearchAllRequest;)Lcom/bapis/bilibili/polymer/app/search/v1/SearchAllResponse;  0x11
 * searchAll(Lcom/bapis/bilibili/polymer/app/search/v1/SearchAllRequest;Lcom/bilibili/lib/moss/api/MossResponseHandler;)V                0x11
 * ```
 * 两条都是 `0x11 = PUBLIC|FINAL` ⇒ **具体方法，可挂**。同步重载是**改返回值**的钩
 * （`val reply = chain.proceed()` → 过滤 → `return 过滤后的 reply`），比代理 handler 更干净；
 * 异步重载照 [TopActivityFeature] 的办法代理 handler。**两条都装**，因为宿主走哪条不确定，
 * 装钩报告会分别登记 `armed`，真机日志一看就知道实际生效的是哪条。
 *
 * 过滤逻辑本身在 [SearchTypeFilter]（纯函数，有单测）；本对象只负责反射。
 * 任何一环失败 ⇒ 原样 `chain.proceed()`，宁漏勿误杀。
 */
internal object SearchPurifyFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE_SYNC = 43
    private const val SITE_ASYNC = 44

    private const val SIG_SYNC = "adblock.search.types(SearchMoss#searchAll sync return filter)"
    private const val SIG_ASYNC = "adblock.search.types(SearchMoss#searchAll async handler proxy)"

    /** moss 搜索服务客户端（宿主 classes14.dex）。 */
    internal const val MOSS_SERVICE = "com.bapis.bilibili.polymer.app.search.v1.SearchMoss"

    internal const val REQUEST = "com.bapis.bilibili.polymer.app.search.v1.SearchAllRequest"

    internal const val MOSS_HANDLER = "com.bilibili.lib.moss.api.MossResponseHandler"


    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES).isNotEmpty()

    internal fun summary(): String =
        "按类型净化搜索结果：" + SearchTypeFilter.summary(Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES))

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(SITE_SYNC, SIG_SYNC, false, false, "adblock.search.types 为空或总闸关闭（未装钩）")
            register(SITE_ASYNC, SIG_ASYNC, false, false, "adblock.search.types 为空或总闸关闭（未装钩）")
            return
        }

        val serviceCls = runCatching { Class.forName(MOSS_SERVICE, false, cl) }.getOrNull()
        val requestCls = runCatching { Class.forName(REQUEST, false, cl) }.getOrNull()
        if (serviceCls == null || requestCls == null) {
            register(SITE_SYNC, SIG_SYNC, false, false, "$MOSS_SERVICE / $REQUEST 在宿主上不存在")
            register(SITE_ASYNC, SIG_ASYNC, false, false, "$MOSS_SERVICE / $REQUEST 在宿主上不存在")
            return
        }

        // ---- 同步重载：改返回值 ----------------------------------------------------
        val syncOk = runCatching {
            // ★ 2026-11-26 9.20：Moss 同步入口改名 `searchAll` → `executeSearchAll`
            //   （旧名只剩 (Req,MossResponseHandler)V 异步重载，与 playView 同源）。
            val target = serviceCls.methods.firstOrNull {
                it.name == "executeSearchAll" && it.parameterTypes.size == 1
            } ?: serviceCls.methods.firstOrNull {
                it.name == "searchAll" && it.parameterTypes.size == 1
            } ?: return@runCatching false
            xp.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_SYNC, SIG_SYNC))
                .intercept { chain ->
                    filterReply(chain.proceed())
                }
            true
        }.getOrDefault(false)
        if (syncOk) {
            register(SITE_SYNC, SIG_SYNC, true, true, "searchAll(SearchAllRequest) 返回值已接过滤")
        } else {
            register(SITE_SYNC, SIG_SYNC, false, false, "$MOSS_SERVICE#searchAll(SearchAllRequest) 不可挂")
        }

        // ---- 异步重载：代理 handler -------------------------------------------------
        val handlerCls = runCatching { Class.forName(MOSS_HANDLER, false, cl) }.getOrNull()
        val asyncOk = runCatching {
            if (handlerCls == null) return@runCatching false
            val target = serviceCls.methods.firstOrNull {
                it.name == "searchAll" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            xp.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_ASYNC, SIG_ASYNC))
                .intercept { chain ->
                    val delegate = chain.args.getOrNull(1)
                    val proxy = runCatching { proxyHandler(delegate, handlerCls) }.getOrNull()
                    if (proxy == null) {
                        chain.proceed()
                    } else {
                        chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
                    }
                }
            true
        }.getOrDefault(false)
        if (asyncOk) {
            register(SITE_ASYNC, SIG_ASYNC, true, true, "searchAll(SearchAllRequest, MossResponseHandler) handler 已代理")
        } else {
            register(SITE_ASYNC, SIG_ASYNC, false, false, "$MOSS_SERVICE#searchAll(SearchAllRequest, MossResponseHandler) 不可挂")
        }
    }

    /** 用 [Proxy] 包一层真 handler：`onNext` 的 [RESPONSE] 载荷过滤后转发，其余原样转发。 */
    private fun proxyHandler(delegate: Any?, handlerCls: Class<*>): Any? {
        if (delegate == null) return null
        return Proxy.newProxyInstance(
            handlerCls.classLoader ?: SearchPurifyFeature::class.java.classLoader,
            arrayOf(handlerCls),
        ) { _, method, args ->
            val forward = { method.invoke(delegate, *(args ?: emptyArray())) }
            when {
                method.declaringClass == Any::class.java -> forward()
                method.name == "onNext" -> {
                    filterReply(args?.firstOrNull())
                    runCatching { forward() }.getOrNull()
                }
                else -> runCatching { forward() }.getOrNull()
            }
        }
    }

    /**
     * 把 [RESPONSE] 里命中类型的条目删掉。
     *
     * 删法是**逆序** `removeItem(index)`（上游 `SearchAll.kt:150` 同款）—— 正序删会让后面的下标失效。
     */
    private fun filterReply(reply: Any?): Any? {
        if (reply == null) return reply
        val types = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES)
        if (types.isEmpty()) return reply
        return runCatching {
            val items = invokeNoArg(reply, "getItemList") as? List<*> ?: return reply
            val remove = items.indices.filter { i ->
                SearchTypeFilter.shouldRemove(invokeNoArg(items[i], "getLinktype") as? String, types)
            }
            if (remove.isEmpty()) return reply
            val removeItem = reply.javaClass.getMethod("removeItem", Integer.TYPE)
            remove.asReversed().forEach { removeItem.invoke(reply, it) }
            Logger.i("adblock", "search purify: removed ${remove.size}/${items.size} item(s) by type")
            reply
        }.getOrDefault(reply)
    }

    private fun invokeNoArg(target: Any?, name: String): Any? =
        runCatching { target?.javaClass?.getMethod(name)?.invoke(target) }.getOrNull()

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String): Boolean =
        HookRegistry.register(F, site, sig, resolved, armed, reason)
}
