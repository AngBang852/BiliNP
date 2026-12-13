package com.bilipnp.app.feature.adblock

import android.content.Intent
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 搜索页三项净化（2026-12-02 第二轮，9.21 实测锚点）：
 *
 * 1. **移除搜索框内文字**：`SearchMoss#executeDefaultWords` / `#defaultWords` 返回空回包；
 *    `BiliMainSearchActivity#J9(Intent)` / `BiliMainSearchCoreFragment#onStart` 里
 *    `search_default_word` 路由参数一并移除（首页胶囊词直填路径）。
 * 2. **移除bilibili热搜榜单**：`SearchSquareType#getList()` 里 `type=="trending"` 返回空表。
 * 3. **移除搜索发现**：`SearchSquareType#getList()` 里 `type=="recommend"` 返回空表；
 *    `SearchReferral#getList()` 也返回空表（「猜你想搜」）。
 *
 * 9.21 实证（dexsql）：
 * - `kntr.app.search.repository.a#g` / `#i` 分别请求
 *   `https://app.bilibili.com/x/v2/search/square` / `.../recommend`；
 * - 模型 `com.bilibili.search2.api.SearchSquareType`（`getType/getList`）与
 *   `SearchReferral`（`getList`）仍在位；
 * - 默认词服务 `com.bapis.bilibili.app.interfaces.v1.SearchMoss`
 *   （`executeDefaultWords` / `defaultWords`）仍在位。
 *
 * 旧的 `yme2` 解析器钩子是 9.20 锚点，9.21 不命中；这里改为钩**模型 getter**，
 * 不依赖具体解析器，因此热搜/发现能真正清空。
 */
internal object SearchPurifyHost {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE_SQUARE = 59
    private const val SITE_RECOMMEND_FEED = 60
    private const val SITE_WORDS_SYNC = 61
    private const val SITE_WORDS_ASYNC = 62
    private const val SITE_INTENT_EXTRA = 63
    private const val SITE_SQUARE_MODEL = 64
    private const val SITE_WORDS_GETTER = 65
    private const val SITE_RESULT_CLEAN = 67
    private const val SITE_DEFAULT_WORD_SETTER = 68
    private const val SITE_DEFAULT_WORD_MODEL = 70

    private const val SIG_SQUARE = "adblock.search.hide_blocks(square json)"
    private const val SIG_RECOMMEND_FEED = "adblock.search.hide_blocks(SearchReferral#getList)"
    private const val SIG_WORDS_SYNC = "adblock.search.hide_input_text(SearchMoss#executeDefaultWords)"
    private const val SIG_WORDS_ASYNC = "adblock.search.hide_input_text(SearchMoss#defaultWords)"
    private const val SIG_INTENT_EXTRA = "adblock.search.hide_input_text(search_default_word extra)"
    private const val SIG_SQUARE_MODEL = "adblock.search.hide_blocks(SearchSquareType#getList)"
    private const val SIG_WORDS_GETTER = "adblock.search.hide_input_text(DefaultWordsReply getters)"
    private const val SIG_RESULT_CLEAN = "adblock.search.clean(SearchReply#getItemsList)"
    private const val SIG_DEFAULT_WORD_SETTER = "adblock.search.hide_input_text(nhi#b -> empty word)"
    private const val SIG_DEFAULT_WORD_MODEL = "adblock.search.hide_input_text(nyd2#a -> empty word)"

    private const val SQUARE_PARSER = "yme2"
    private const val RECOMMEND_MODEL = "com.bilibili.search2.api.SearchReferral"
    private const val SQUARE_MODEL = "com.bilibili.search2.api.SearchSquareType"
    private const val GENERAL_RESPONSE = "com.bilibili.okretro.GeneralResponse"
    private const val SEARCH_MOSS = "com.bapis.bilibili.app.interfaces.v1.SearchMoss"

    // 2026-12-13 锚点化（anchors/anchors.json）：两处 `getList` 的类名/返回类型进锚点表，
    // 9.22 改包名时扫描器能直接报 GONE，不用等真机看到热搜又冒出来。
    private const val ANCHOR_SEARCH_SQUARE = "search.square.model"
    private const val ANCHOR_SEARCH_REFERRAL = "search.referral.model"
    private const val ANCHOR_SEARCH_WORDS_SYNC = "search.words.sync"
    private const val ANCHOR_SEARCH_WORDS_ASYNC = "search.words.async"
    private const val WORDS_REPLY = "com.bapis.bilibili.app.interfaces.v1.DefaultWordsReply"
    private const val WORDS_HANDLER = "com.bilibili.lib.moss.api.MossResponseHandler"
    private const val SEARCH_ACTIVITY = "com.bilibili.search2.main.BiliMainSearchActivity"
    private const val SEARCH_FRAGMENT = "com.bilibili.search2.main.BiliMainSearchCoreFragment"
    private const val EXTRA_WORD = "search_default_word"
    private const val SEARCH_REPLY = "com.bapis.bilibili.app.interfaces.v1.SearchReply"
    private const val K_SEARCH_REPLY = "com.bapis.bilibili.app.interfaces.v1.KSearchReply"
    private const val CURSOR_ITEM = "com.bapis.bilibili.app.interfaces.v1.CursorItem"

    private const val TYPE_TRENDING = "trending"
    private const val TYPE_RECOMMEND = "recommend"

    private val armed = AtomicBoolean(false)

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            (Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT) ||
                Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_TRENDING) ||
                Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_DISCOVER) ||
                Prefs.bool(Prefs.K_ADBLOCK_SEARCH_CLEAN))

    private fun inputTextOn(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT)

    private fun trendingOn(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_TRENDING)

    private fun discoverOn(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_DISCOVER)

    private fun cleanOn(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_SEARCH_CLEAN)

    /** 纯函数：`SearchSquareType.type` 为此值的区块是否要清空。 */
    internal fun shouldClearBlock(type: String?, hideTrending: Boolean, hideDiscover: Boolean): Boolean =
        (type == TYPE_TRENDING && hideTrending) ||
            (type == TYPE_RECOMMEND && hideDiscover)

    internal fun installEarly(xp: XposedInterface, cl: ClassLoader) {
        if (!armed.compareAndSet(false, true)) return
        if (!armAll(xp, cl, "early")) armed.set(false)
    }

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (armed.get()) {
            Logger.i("hook", "adblock.search.hide_blocks already handled by early install; skip")
            return
        }
        if (!enabled()) {
            val why = "三个搜索净化开关都关或总闸关闭（未装钩）"
            register(SITE_SQUARE, SIG_SQUARE, false, false, why)
            register(SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED, false, false, why)
            register(SITE_WORDS_SYNC, SIG_WORDS_SYNC, false, false, why)
            register(SITE_WORDS_ASYNC, SIG_WORDS_ASYNC, false, false, why)
            register(SITE_INTENT_EXTRA, SIG_INTENT_EXTRA, false, false, why)
            register(SITE_SQUARE_MODEL, SIG_SQUARE_MODEL, false, false, why)
            register(SITE_WORDS_GETTER, SIG_WORDS_GETTER, false, false, why)
            return
        }
        armed.set(true)
        armAll(xp, cl, "deferred")
    }

    private fun armAll(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean {
        var any = installSquareJson(xp, cl, phase)
        any = installSquareModel(xp, cl, phase) || any
        any = installRecommendFeed(xp, cl, phase) || any
        any = installWordsSync(xp, cl, phase) || any
        any = installWordsAsync(xp, cl, phase) || any
        any = installIntentExtra(xp, cl, phase) || any
        any = installWordsGetters(xp, cl, phase) || any
        any = installResultClean(xp, cl, phase) || any
        any = installDefaultWordSetter(xp, cl, phase) || any
        any = installDefaultWordModel(xp, cl, phase) || any
        return any
    }

    private inline fun arm(
        site: Int,
        sig: String,
        armedReason: String,
        body: () -> String?,
    ): Boolean {
        val reason = runCatching(body).fold(
            onSuccess = { it },
            onFailure = { it.message ?: it.javaClass.simpleName },
        )
        return if (reason == null) {
            register(site, sig, true, true, armedReason)
            // 成功路径也留一行：否则真机上只能从 HookRegistry 的汇总里猜，
            // 而锚点化的目的就是「日志里能直接看到装没装上、走的哪个候选」。
            Logger.i("adblock", "search purify armed: $armedReason")
            true
        } else {
            register(site, sig, false, false, reason)
            false
        }
    }

    // ---- site 59：okhttp/JSON 面（兜底；9.21 主要走 site64） --------------------------

    private fun installSquareJson(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_SQUARE, SIG_SQUARE,
        "[$phase] armed on $SQUARE_PARSER#a(ResponseBody) after（命中区块 SearchSquareType.list 置空）",
    ) {
        val parserCls = Class.forName(SQUARE_PARSER, false, cl)
        val method = parserCls.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].name == "okhttp3.ResponseBody"
        } ?: return@arm "yme2#a(ResponseBody)GeneralResponse not resolvable"
        val responseCls = Class.forName(GENERAL_RESPONSE, false, cl)
        val dataField = responseCls.getField("data")
        val squareCls = Class.forName(SQUARE_MODEL, false, cl)
        val getType = squareCls.getMethod("getType")
        val setList = squareCls.getMethod("setList", List::class.java)
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_SQUARE, SIG_SQUARE))
            .intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val hideTrending = trendingOn()
                    val hideDiscover = discoverOn()
                    if ((hideTrending || hideDiscover) && responseCls.isInstance(result)) {
                        val data = dataField.get(result) as? List<*>
                        var cleared = 0
                        data?.forEach { el ->
                            if (el == null || !squareCls.isInstance(el)) return@forEach
                            val type = getType.invoke(el) as? String
                            if (shouldClearBlock(type, hideTrending, hideDiscover)) {
                                setList.invoke(el, ArrayList<Any?>())
                                cleared++
                            }
                        }
                        if (cleared > 0) Logger.i("adblock", "search hide blocks: cleared $cleared square block(s)")
                    }
                }
                result
            }
        null
    }

    // ---- site 64：SearchSquareType#getList（9.21 真正读点，热搜/发现都在这） ------------

    private fun installSquareModel(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_SQUARE_MODEL, SIG_SQUARE_MODEL,
        "[$phase] armed on $SQUARE_MODEL#getList（trending/recommend 返回空表）",
    ) {
        val getList = AnchorResolver.resolveMethod(ANCHOR_SEARCH_SQUARE, cl)
            ?: return@arm "anchor miss: $ANCHOR_SEARCH_SQUARE"
        val squareCls = getList.declaringClass
        val getType = squareCls.getMethod("getType")
        xp.hook(getList)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_SQUARE_MODEL, SIG_SQUARE_MODEL))
            .intercept { chain ->
                val original = chain.proceed()
                if (!(trendingOn() || discoverOn())) return@intercept original
                val type = runCatching { getType.invoke(chain.thisObject) as? String }.getOrNull()
                if (shouldClearBlock(type, trendingOn(), discoverOn()) &&
                    original is List<*> && original.isNotEmpty()
                ) {
                    Logger.i("adblock", "search hide blocks: square $type list cleared (${original.size})")
                    emptyList<Any?>()
                } else {
                    original
                }
            }
        null
    }

    // ---- site 60：SearchReferral#getList（猜你想搜 / 发现 feed） ------------------------

    private fun installRecommendFeed(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED,
        "[$phase] armed on $RECOMMEND_MODEL#getList after（SearchReferral\$Guess 列表清空）",
    ) {
        val method = AnchorResolver.resolveMethod(ANCHOR_SEARCH_REFERRAL, cl)
            ?: return@arm "anchor miss: $ANCHOR_SEARCH_REFERRAL"
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED))
            .intercept { chain ->
                val original = chain.proceed()
                if (discoverOn() && original is List<*> && original.isNotEmpty()) {
                    Logger.i("adblock", "search hide blocks: SearchReferral.list cleared (${original.size})")
                    emptyList<Any?>()
                } else {
                    original
                }
            }
        null
    }

    // ---- site 61：默认词同步（SearchMoss#executeDefaultWords -> 空回包） ----------------

    private fun installWordsSync(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_WORDS_SYNC, SIG_WORDS_SYNC,
        "[$phase] armed on $SEARCH_MOSS#executeDefaultWords -> 空 DefaultWordsReply",
    ) {
        val method = AnchorResolver.resolveMethod(ANCHOR_SEARCH_WORDS_SYNC, cl)
            ?: return@arm "anchor miss: $ANCHOR_SEARCH_WORDS_SYNC"
        val replyCls = Class.forName(WORDS_REPLY, false, cl)
        val emptyReply = replyCls.getMethod("getDefaultInstance").invoke(null)
            ?: return@arm "$WORDS_REPLY.getDefaultInstance() returned null"
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_WORDS_SYNC, SIG_WORDS_SYNC))
            .intercept { chain -> if (inputTextOn()) emptyReply else chain.proceed() }
        null
    }

    // ---- site 62：默认词异步（SearchMoss#defaultWords -> 丢弃 onNext） ----------------

    private fun installWordsAsync(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_WORDS_ASYNC, SIG_WORDS_ASYNC,
        "[$phase] armed on $SEARCH_MOSS#defaultWords(req, handler)（onNext 丢弃式代理）",
    ) {
        val method = AnchorResolver.resolveMethod(ANCHOR_SEARCH_WORDS_ASYNC, cl)
            ?: return@arm "anchor miss: $ANCHOR_SEARCH_WORDS_ASYNC"
        val handlerCls = Class.forName(WORDS_HANDLER, false, cl)
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_WORDS_ASYNC, SIG_WORDS_ASYNC))
            .intercept { chain ->
                if (!inputTextOn()) return@intercept chain.proceed()
                val delegate = chain.args.getOrNull(1)
                val proxy = runCatching { dropOnNextProxy(delegate, handlerCls) }.getOrNull()
                if (proxy == null) chain.proceed()
                else chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
            }
        null
    }

    private fun dropOnNextProxy(delegate: Any?, handlerCls: Class<*>): Any? {
        if (delegate == null) return null
        return Proxy.newProxyInstance(
            handlerCls.classLoader ?: SearchPurifyHost::class.java.classLoader,
            arrayOf(handlerCls),
        ) { _, method, args ->
            when {
                method.declaringClass == Any::class.java -> method.invoke(delegate, *(args ?: emptyArray()))
                method.name == "onNext" && inputTextOn() -> null
                else -> runCatching { method.invoke(delegate, *(args ?: emptyArray())) }.getOrNull()
            }
        }
    }

    // ---- site 63：search_default_word 路由参数（首页胶囊直填） -------------------------

    private fun installIntentExtra(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_INTENT_EXTRA, SIG_INTENT_EXTRA,
        "[$phase] armed on BiliMainSearchActivity#J9 / BiliMainSearchCoreFragment#onStart" +
            "（移除 search_default_word extra）",
    ) {
        var armedCount = 0
        runCatching {
            val cls = Class.forName(SEARCH_ACTIVITY, false, cl)
            val method = cls.declaredMethods.firstOrNull {
                it.name == "J9" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Intent::class.java
            } ?: return@runCatching
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_INTENT_EXTRA, "$SIG_INTENT_EXTRA#J9"))
                .intercept { chain ->
                    if (inputTextOn()) (chain.getArg(0) as? Intent)?.removeExtra(EXTRA_WORD)
                    chain.proceed()
                }
            armedCount++
        }
        runCatching {
            val cls = Class.forName(SEARCH_FRAGMENT, false, cl)
            val method = cls.getDeclaredMethod("onStart")
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_INTENT_EXTRA, "$SIG_INTENT_EXTRA#onStart"))
                .intercept { chain ->
                    if (inputTextOn()) {
                        runCatching {
                            val fragment = chain.thisObject
                            val activity = fragment.javaClass.getMethod("getActivity").invoke(fragment)
                            val intent = activity?.javaClass?.getMethod("getIntent")?.invoke(activity) as? Intent
                            intent?.removeExtra(EXTRA_WORD)
                        }
                    }
                    chain.proceed()
                }
            armedCount++
        }
        if (armedCount == 0) "search activity/fragment anchors not resolvable" else null
    }

    // ---- site 65：DefaultWordsReply 读点兜底（word/value/show 置空） ------------------

    private fun installWordsGetters(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_WORDS_GETTER, SIG_WORDS_GETTER,
        "[$phase] armed on $WORDS_REPLY getWord/getValue/getShow（空串兜底）",
    ) {
        val cls = Class.forName(WORDS_REPLY, false, cl)
        var armedCount = 0
        for (name in listOf("getWord", "getValue", "getShow")) {
            val method = runCatching { cls.getMethod(name) }.getOrNull() ?: continue
            // ★★ 2026-12-04 修：原来这三个 getter 一律返回 `""`。
            //   `getShow` 若是 `boolean`（字段名 show 的常规形态），宿主拿到 String
            //   会在 `checkcast` / 拆箱处抛 `ClassCastException` —— 直接崩搜索页。
            //   现在按**返回类型**给对应的空值；类型不认识就跳过该 getter（宁可不拦，也不崩）。
            val rt = method.returnType
            val emptyValue: Any? = when {
                rt == java.lang.Boolean.TYPE || rt == java.lang.Boolean::class.java -> false
                rt == java.lang.Integer.TYPE || rt == java.lang.Integer::class.java -> 0
                rt == java.lang.Long.TYPE || rt == java.lang.Long::class.java -> 0L
                rt == String::class.java -> ""
                else -> null
            }
            if (emptyValue == null) {
                Logger.w(
                    "adblock",
                    "search words: $name() 返回 ${rt.simpleName}，无法安全置空，跳过",
                )
                continue
            }
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_WORDS_GETTER, "$SIG_WORDS_GETTER#$name"))
                .intercept { chain -> if (inputTextOn()) emptyValue else chain.proceed() }
            armedCount++
        }
        if (armedCount == 0) "DefaultWordsReply getters not resolvable" else null
    }

    // ---- site 66：搜索结果广告卡（SearchReply#getItemsList 过滤） --------------------

    private fun installResultClean(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean = arm(
        SITE_RESULT_CLEAN, SIG_RESULT_CLEAN,
        "[$phase] armed on $SEARCH_REPLY#getItemsList / $K_SEARCH_REPLY#getItems（广告卡过滤）",
    ) {
        val itemCls = runCatching { Class.forName(CURSOR_ITEM, false, cl) }.getOrNull()
        val getCase = itemCls?.let { runCatching { it.getMethod("getCardItemCase") }.getOrNull() }
        if (itemCls == null || getCase == null) {
            return@arm "CursorItem#getCardItemCase not resolvable"
        }
        var armedCount = 0
        for ((className, methodName) in listOf(SEARCH_REPLY to "getItemsList", K_SEARCH_REPLY to "getItems")) {
            runCatching {
                val cls = Class.forName(className, false, cl)
                val method = cls.getMethod(methodName)
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_RESULT_CLEAN, "$SIG_RESULT_CLEAN#$className#$methodName"))
                    .intercept { chain ->
                        val original = chain.proceed()
                        if (!cleanOn() || original !is List<*> || original.isEmpty()) {
                            original
                        } else {
                            val kept = original.filterNot { isAdItem(it, getCase) }
                            if (kept.size != original.size) {
                                Logger.i(
                                    "adblock",
                                    "search clean: removed ${original.size - kept.size} ad item(s) via $className",
                                )
                                kept
                            } else {
                                original
                            }
                        }
                    }
                armedCount++
            }
        }
        if (armedCount == 0) "SearchReply#getItemsList / KSearchReply#getItems not resolvable" else null
    }

    private fun isAdItem(item: Any?, getCase: Method): Boolean {
        if (item == null) return false
        val case = runCatching { getCase.invoke(item)?.toString() }.getOrNull().orEmpty()
        return case.contains("CM", true) || case.contains("AD", true)
    }

    // ---- site 68：搜索框默认词 setter（nhi#b，所有写入路径的漏斗） ------------------

    private fun installDefaultWordSetter(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_DEFAULT_WORD_SETTER, SIG_DEFAULT_WORD_SETTER,
        "[$phase] armed on nhi#b(owner, word, state)（word 强制空串）",
    ) {
        val cls = Class.forName("nhi", false, cl)
        val method = cls.declaredMethods.firstOrNull {
            it.name == "b" && it.parameterCount == 3 &&
                it.parameterTypes[1] == String::class.java
        } ?: return@arm "nhi#b(LifecycleOwner,String,ltt0) not resolvable"
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_DEFAULT_WORD_SETTER, SIG_DEFAULT_WORD_SETTER))
            .intercept { chain ->
                if (inputTextOn()) {
                    chain.proceed(arrayOf(chain.getArg(0), "", chain.getArg(2)))
                } else {
                    chain.proceed()
                }
            }
        null
    }

    // ---- site 70：默认词模型 nyd2#a()（搜索框最终读点） ----------------------------

    private fun installDefaultWordModel(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_DEFAULT_WORD_MODEL, SIG_DEFAULT_WORD_MODEL,
        "[$phase] armed on nyd2#a()Ljava/lang/String;（默认词空串）",
    ) {
        val cls = Class.forName("nyd2", false, cl)
        val method = cls.getMethod("a")
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_DEFAULT_WORD_MODEL, SIG_DEFAULT_WORD_MODEL))
            .intercept { chain -> if (inputTextOn()) "" else chain.proceed() }
        null
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }
}
