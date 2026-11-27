package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 菜单项「净化搜索页面」的**宿主数据面**装钩层（sites 57-61，2026-11-06 补）。
 *
 * ## 为什么 site45（okhttp JSON 改写）在 7.4.0 上一条都不命中
 *
 * 用户原话：「搜索页的净化搜索页面功能默认关键词、热搜、发现三个地方都没屏蔽掉」。
 * dexsql（`_scratch/phone-bili-base-20261026.apk`，dataset-8）复查结论 ——
 * **三处数据源根本不走 site45 钩的那条 moss okhttp 汇聚点**：
 *
 * 1. **默认关键词**（搜索页自己的搜索框提示词）：
 *    retrofit 注解表里**没有** `/x/v2/search/defaultwords`（strings 全 dex 0 命中）；
 *    实际走 **moss gRPC**：`com.bilibili.search.api.h#k` →
 *    `new com.bapis.bilibili.app.interfaces.v1.SearchMoss()` →
 *    `defaultWords(DefaultWordsReq)DefaultWordsReply`（access 0x11 = PUBLIC|FINAL，可挂）。
 *    `h#k` 对 `reply == null` 显式回落 `return null` ⇒ 下游可容忍空结果；
 *    回包映射 `DefaultKeyword(reply)` → `BiliMainSearchDiscoverFragment#P5(DefaultKeyword)`
 *    把词写进搜索框提示。全 dex 复查：`SearchMoss#defaultWords` 的业务消费者
 *    **只有 `h#k` 一家**（dataset-11 method_calls 实证）。
 * 2. **热搜 + 发现区块**：搜索落地页 `BiliMainSearchDiscoverFragment` 的区块数据来自
 *    okretro REST（不是 moss）：`SearchService.getSquareContent` @GET `x/v2/search/square`，
 *    响应交给**专用解析器**（`BiliCall.setParser`）。7.4.0 是
 *    `com.bilibili.search.discover.e#a(ResponseBody)GeneralResponse`，
 *    **9.20 该解析器被 R8 挪进默认包 = `yme2`**（descriptor `Lyme2;`，无包名）：
 *    `yme2#a(ResponseBody)GeneralResponse` 用 **fastjson** 解析 `data.list` /
 *    `data.modules` / `data` 三选一，逐元素映射为
 *    `com.bilibili.search2.api.SearchSquareType`，其 `type` 取值 = `SquareTypes` 枚举：
 *    **TRENDING="trending"（热搜）/ RECOMMEND="recommend"（发现）/ HISTORY="history"（搜索历史）**，
 *    `list` 字段 = 该区块的条目（trending→`SearchRank`，recommend→`SearchReferral$Guess`），
 *    最终 `GeneralResponse.data = List<SearchSquareType>`。
 *    ⇒ 钩 `yme2#a` after，把命中区块的 `list` 置空（上游 `SearchSquare.kt` 的
 *    `data.list = []` 同语义：保留区块骨架、清空条目，UI 对空区块不渲染）。
 * 3. **发现（猜你想搜 feed）**：`SearchService.guessRecommend` @GET `/x/v2/search/recommend`，
 *    走 okretro **默认 Gson 转换器**（fastjson 钩面看不见），回包模型
 *    `com.bilibili.search2.api.SearchReferral`（9.18 起从 `search.api` 迁 `search2.api`）。
 *    该模型 `getList()` 在全 dex 只有 **两个消费者**（dexsql method_calls 实证）：
 *    `xki#onDataSuccess(Object)`（相等于 7.4.0 的 `discover.b$a`）与
 *    `MainSearchViewModel$requestUpdateGuess$1#invokeSuspend` —— 后者还会把这份
 *    `List<SearchReferral$Guess>` **回填进 `type=="recommend"` 的 square 区块**
 *    （`newType.setList(guesses)`），即「发现」区块真正的数据源。
 *    ⇒ 钩 `SearchReferral#getList` after 返回空表，两条消费路径同时清空，
 *    且**晚于** site59 的区块清空执行 —— 不会被回填覆盖。
 *
 * ## ★ 首次进搜索页残留词的根因（2026-11-06 用户反馈「搜索框内开始进还有文字，重进就没文字了」）
 *
 * dataset-11 dexsql 取证 —— 搜索框文字的唯一写入漏斗是
 * `BiliMainSearchDiscoverFragment#P5(DefaultKeyword)` → `s.C8(word)`（全 dex 里
 * 搜索语境下 `C8` 的调用方只有 `P5`），而 **`P5` 有两条互不相干的供给路径**：
 *
 * - **路径 A（LiveData，已被 site57/58 覆盖）**：`b#f` 分支② →
 *   `BLRouter.getServices(com.bilibili.app.comm.list.common.api.d)`（路由注册名
 *   `"default"`，实现类 `DefaultKeywordImpl`）→ `a(I,String,Z)LiveData` →
 *   `DefaultKeywordImpl#d` → `h#f(...)` → bolts `Task.callInBackground` →
 *   `h#k` → moss `defaultWords`（同步重载在后台线程跑，方法级 hook 照样拦得到）→
 *   回调 `DefaultKeywordImpl$a#onDataSuccess` → observer `discover/a` → `b#g` → `P5`。
 * - **路径 B（Intent extra 直填，完全离线 —— 就是残留源头，site61 补）**：
 *   首页搜索胶囊点击 `BaseMainFrameFragment#nt(View)` 打开
 *   `activity://main/stardust-search`，并通过路由 extras lambda
 *   （`h#invoke → Pr → mt`）把**首页胶囊当前词模型**（`field q`，`api.c`）
 *   `JSON.toJSONString` 塞进路由参数 **`search_default_word`**
 *   （`HomeFragmentV2#it` 同型，`field X`）；`BiliMainSearchActivity#o9(Intent)`
 *   里 `i.r(uri)`（= `activity://main/stardust-search` 或
 *   `bilibili://stardust-search`）命中后读出该 extra，交给
 *   **`BiliMainSearchDiscoverDataLoader`（`com.bilibili.search.discover.b`）#f** 的
 *   **分支①**：`json` 非空白 → `JSON.parseObject(json, DefaultKeyword)` →
 *   `P5(kw)` —— **不发任何网络请求，moss 钩（site57/58）天然看不见**。
 *   extra 是 Intent 传参，只在「从首页胶囊**新开**搜索页」时存在 ⇒ 首次进有词；
 *   之后（重进走路径 A / 或首页胶囊模型被轮播刷新）都汇入已被清空的链路 ⇒
 *   重进无词 —— 与用户反馈逐字吻合。
 *
 * **修法（site61）**：钩 `b#f(LifecycleOwner;String;Context;c)` **before**，
 * 「默认关键词」勾选时把第 2 参（extra JSON）置 `""` ⇒ 宿主自然落入分支②
 * （LiveData），其回包已被 site57/58 清空 ⇒ `P5(空 DefaultKeyword)` →
 * `C8("")`（`DefaultKeyword(空回包).word` = protobuf 缺省 `""`，实证构造器），
 * 终态与用户确认正常的「重进」完全一致；`b#f` 是该 extra 的**唯一读取侧漏斗**
 * （`search_default_word` 字符串全 dex 只有 3 处：o9 读 + mt/it 写），切这里
 * 覆盖现有与将来的全部写入方。
 *
 * ## ★ 装钩时序（早装，2026-11-06 随本问题一并收紧）
 *
 * 本 feature 原在 `registerFeatures` 里装，而那里要等 `DexWarmUp.awaitReady`
 * （真机日志实测 +0.4~3.2s）；启动期极快的搜索页数据预取（如深链直达搜索）
 * 可能落在未装钩窗口。五条钩全部只用 `Class.forName` + 反射、**零 DexKit 依赖**，
 * 因此对齐 `HomeSearchTextFeature.installEarly` 先例，把主装载点提前到
 * `Module.onPackageLoaded`（此刻在任何 UI/网络之前）；`install` 保留为晚装兜底。
 *
 * ## 开关键
 *
 * 复用 [Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES]（`adblock.search.purify_types`，
 * 取值 `words`/`trending`/`recommend`）—— 菜单 `SearchPurifyMenu` 写的就是它，
 * 与 site45 同键。**开关在拦截器里现查**（早装时 `Prefs` 还没 init，装钩阶段
 * 判不了；顺带让改菜单免重启生效）；总闸（master + feat.adblock）一并收进
 * [wordsOn]/[recommendOn]/site59 的 tokens 门 —— 早装常驻钩子在开关全关时
 * 全部原样透传，零行为变化（BLOCKER-3）。
 *
 * ## 降级
 *
 * 每条 hook 独立 runCatching + PROTECTIVE：类缺失/方法缺失/hook 抛错按未装如实登记
 * MISSED，不影响宿主与其它功能；命中判定失败一律放行原响应（宁漏勿误杀）。
 * 早装一条都没装上时放开幂等闸，允许晚装兜底重试。
 * site45（okhttp 改写）保留不动 —— 未来版本若把这三条搬回 moss REST，它仍能兜住。
 */
internal object SearchPurifyHost {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    // adblock 号段占用：0-22、41-46、55、56；site47-54 是 AB 配置面。57-60 为本 feature
    // 既有空位；61 = stardust extra 置空（2026-11-06 首次进搜索页残留词修复）。
    private const val SITE_WORDS_SYNC = 57
    private const val SITE_WORDS_ASYNC = 58
    private const val SITE_SQUARE = 59
    private const val SITE_RECOMMEND_FEED = 60
    private const val SITE_WORDS_EXTRA = 61

    private const val SIG_WORDS_SYNC =
        "adblock.search.purify_types(SearchMoss#defaultWords sync -> empty reply)"
    private const val SIG_WORDS_ASYNC =
        "adblock.search.purify_types(SearchMoss#defaultWords async handler proxy drop onNext)"
    private const val SIG_SQUARE =
        "adblock.search.purify_types(yme2#a square blocks clear trending/recommend list)"
    private const val SIG_RECOMMEND_FEED =
        "adblock.search.purify_types(SearchReferral#getList -> emptyList)"
    private const val SIG_WORDS_EXTRA =
        "adblock.search.purify_types(zki#b blank stardust search_default_word extra)"

    /** moss 默认关键词服务客户端（7.4.0 实测在位，方法 access 0x11）。 */
    private const val MOSS_SERVICE = "com.bapis.bilibili.app.interfaces.v1.SearchMoss"
    private const val MOSS_REPLY = "com.bapis.bilibili.app.interfaces.v1.DefaultWordsReply"
    private const val MOSS_HANDLER = "com.bilibili.lib.moss.api.MossResponseHandler"

    /**
     * 搜索落地页 square 区块解析器（9.20 结构匹配）。
     * 旧 `com.bilibili.search.discover.e#a(ResponseBody)` 已随 search.* 模块迁移消失；
     * 9.20 的继任者是**默认包**里的 `yme2`（descriptor `Lyme2;`，R8 去了包名），
     * `yme2#a(ResponseBody)GeneralResponse` 解析 `x/v2/search/square`，
     * 返回的 `GeneralResponse.data` = `List<SearchSquareType>`。
     * 本钩 after 清命中区块的 `SearchSquareType.list`。
     */
    private const val SQUARE_PARSER = "yme2"

    /**
     * guessRecommend（「猜你想搜」）回包模型（9.20 结构匹配）。
     * `com.bilibili.search2.api.SearchReferral#getList()` 全 dex 只有两个消费者
     * （`xki#onDataSuccess` 与 `MainSearchViewModel$requestUpdateGuess$1#invokeSuspend`），
     * 且后者会把列表回填进 `type=="recommend"` 的 square 区块 —— 钩 getter 一处覆盖两路。
     */
    private const val RECOMMEND_MODEL = "com.bilibili.search2.api.SearchReferral"

    /**
     * 搜索落地页数据装载器（stardust extra 消费点，9.20 结构匹配）。
     * `zki#b(LifecycleOwner,String,u7u0)`：静态方法，String 即 `search_default_word`
     * extra JSON（`BiliMainSearchActivity#sa` 与 `BiliMainSearchCoreFragment#onStart`
     * 两条调用方都收口到它）；空白时回落 blconfig 默认词 / IDefaultKeywordService
     * LiveData。本钩 before 直接短路（返回 void），避免任何默认词写进搜索框。
     */
    private const val DISCOVER_LOADER = "zki"

    /**
     * 数据模型（9.20 dexsql class_fields 实证）。
     * ★ 9.18.0 适配：搜索 API 模型迁 `com.bilibili.search2.api.*`，类名保留。
     * `type` / `list` 为 private 字段（access 0x2），只能走 `getType()` / `setList(List)`。
     */
    private const val SQUARE_TYPE = "com.bilibili.search2.api.SearchSquareType"

    /** `yme2#a` 的返回容器：public 字段 `data` 持有 `List<SearchSquareType>`。 */
    private const val GENERAL_RESPONSE = "com.bilibili.okretro.GeneralResponse"

    /** `SearchSquareType.type` 的两个命中取值（SquareTypes 枚举 clinit 实证）。 */
    private const val TYPE_TRENDING = "trending"
    private const val TYPE_RECOMMEND = "recommend"

    /**
     * 幂等闸：早装成功（或至少一条装上）后，晚装兜底直接跳过，
     * 避免 HookRegistry 同 id fail-loud 与重复挂钩。
     */
    private val armed = AtomicBoolean(false)

    /** 总闸：与 site45 同口径（master + feat.adblock + 集合非空）。 */
    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES).isNotEmpty()

    /**
     * 纯函数：「默认关键词」这一项要不要生效（抽出来便于单测）。
     * ★ 含总闸：早装常驻钩子在 master/feat.adblock 关闭时必须原样透传
     * （早装阶段 Prefs 未 init，读到的全是默认 false ⇒ 天然透传）。
     */
    internal fun shouldBlankStardustExtra(
        master: Boolean,
        featAdblock: Boolean,
        tokens: Set<String>,
    ): Boolean = master && featAdblock && SearchPurifyPage.TOKEN_WORDS in tokens

    /** 「默认关键词」勾选了吗（每次调用现查，改菜单即时生效）。 */
    private fun wordsOn(): Boolean =
        shouldBlankStardustExtra(
            Prefs.bool(Prefs.K_MASTER),
            Prefs.bool(Prefs.K_FEAT_ADBLOCK),
            Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES),
        )

    /** 「发现」勾选了吗（square recommend 区块与 guessRecommend feed 共用，含总闸）。 */
    private fun recommendOn(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            SearchPurifyPage.TOKEN_RECOMMEND in Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)

    /**
     * 纯函数：`SearchSquareType.type` 为此值的区块是否要清空（抽出来便于单测）。
     * trending ↔ 勾了热搜；recommend ↔ 勾了发现；history 与其它值永不清理。
     */
    internal fun shouldClearBlock(type: String?, tokens: Set<String>): Boolean =
        (type == TYPE_TRENDING && SearchPurifyPage.TOKEN_TRENDING in tokens) ||
            (type == TYPE_RECOMMEND && SearchPurifyPage.TOKEN_RECOMMEND in tokens)

    /**
     * 早装入口（`Module.onPackageLoaded` 调用）。不读任何开关/上下文 ——
     * 装上五条钩，开关判定全部推迟到 intercept 内（[wordsOn]/[recommendOn] 现查）。
     */
    internal fun installEarly(xp: XposedInterface, cl: ClassLoader) {
        if (!armed.compareAndSet(false, true)) return
        if (!armAll(xp, cl, "early")) {
            // 一条都没装上（典型：宿主类还没进 classloader）——放开闸，让晚装兜底重试。
            armed.set(false)
        }
    }

    /**
     * 晚装兜底（`registerFeatures` → `AdblockFeature.install` 调用）：
     * 早装已成功则跳过（补钩会撞同 id）；早装没跑过/失败则按老语义装
     * （此刻 Prefs 已 init，可以先判开关）。
     */
    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (armed.get()) {
            Logger.i("hook", "adblock.search.purify_types already handled by early install; skip")
            return
        }
        if (!enabled()) {
            val why = "adblock.search.purify_types 为空或总闸关闭（未装钩）"
            register(SITE_WORDS_SYNC, SIG_WORDS_SYNC, false, false, why)
            register(SITE_WORDS_ASYNC, SIG_WORDS_ASYNC, false, false, why)
            register(SITE_WORDS_EXTRA, SIG_WORDS_EXTRA, false, false, why)
            register(SITE_SQUARE, SIG_SQUARE, false, false, why)
            register(SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED, false, false, why)
            return
        }
        armed.set(true)
        armAll(xp, cl, "deferred")
    }

    /** 装五条通道；返回 true = 至少一条装上（供早装幂等闸判定）。 */
    private fun armAll(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean {
        var any = installWordsSync(xp, cl, phase)
        any = installWordsAsync(xp, cl, phase) || any
        any = installWordsExtra(xp, cl, phase) || any
        any = installSquareBlocks(xp, cl, phase) || any
        any = installRecommendFeed(xp, cl, phase) || any
        return any
    }

    /**
     * 统一装钩模板：[body] 正常完成（返回 null）= armed；返回 String = 按该原因 MISSED；
     * body 抛异常 = 按异常原因 MISSED。任何路径都恰好登记一次，绝不 fail-silent。
     */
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
            true
        } else {
            register(site, sig, false, false, reason)
            false
        }
    }

    // ---- site 57：默认关键词（moss 同步重载 → 返回空 DefaultWordsReply） ----------------

    private fun installWordsSync(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_WORDS_SYNC, SIG_WORDS_SYNC,
        "[$phase] armed on $MOSS_SERVICE#defaultWords(req) -> 空 DefaultWordsReply（词/提示为空）",
    ) {
        val mossCls = Class.forName(MOSS_SERVICE, false, cl)
        // ★ 2026-11-26 9.20：同步入口改名 `defaultWords` → `executeDefaultWords`
        //   （旧名只剩 (Req,MossResponseHandler)V 异步重载，与 playView 同源）。
        val method = mossCls.methods.firstOrNull {
            it.name == "executeDefaultWords" && it.parameterTypes.size == 1
        } ?: mossCls.methods.firstOrNull {
            it.name == "defaultWords" && it.parameterTypes.size == 1
        } ?: return@arm "defaultWords(DefaultWordsReq) not resolvable"
        val replyCls = Class.forName(MOSS_REPLY, false, cl)
        val emptyReply = replyCls.getMethod("getDefaultInstance").invoke(null)
            ?: return@arm "$MOSS_REPLY.getDefaultInstance() returned null"
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_WORDS_SYNC, SIG_WORDS_SYNC))
            .intercept { chain ->
                // 返回空回包（word/show 全空）：h#k 正常映射出空词的 DefaultKeyword，
                // 搜索框提示为空；不返回 null（虽然 h#k 有判空，但空回包让下游
                // 日志/上报路径全走正常分支，行为最接近"服务端没下发词"）。
                if (wordsOn()) emptyReply else chain.proceed()
            }
        null
    }

    // ---- site 58：默认关键词（moss 异步重载 → 代理 handler 丢弃 onNext） ----------------

    private fun installWordsAsync(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_WORDS_ASYNC, SIG_WORDS_ASYNC,
        "[$phase] armed on $MOSS_SERVICE#defaultWords(req, handler)（onNext 丢弃式代理）",
    ) {
        val mossCls = Class.forName(MOSS_SERVICE, false, cl)
        val method = mossCls.methods.firstOrNull {
            it.name == "defaultWords" && it.parameterTypes.size == 2
        } ?: return@arm "defaultWords(DefaultWordsReq, MossResponseHandler) not resolvable"
        val handlerCls = Class.forName(MOSS_HANDLER, false, cl)
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_WORDS_ASYNC, SIG_WORDS_ASYNC))
            .intercept { chain ->
                // ★ 早装后本钩常驻：开关关 = 不包代理原样透传（BLOCKER-3 零行为变化），
                //   包 java.lang.reflect.Proxy 虽是透传转发，但仍是可被宿主感知的对象替换。
                if (!wordsOn()) return@intercept chain.proceed()
                val delegate = chain.args.getOrNull(1)
                val proxy = runCatching { dropOnNextProxy(delegate, handlerCls) }.getOrNull()
                if (proxy == null) {
                    chain.proceed()
                } else {
                    chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
                }
            }
        null
    }

    // ---- site 61：stardust extra 直填路径（b#f before 置空 extra JSON） -----------------
    //
    // 首页胶囊 → `activity://main/stardust-search` 携带的 `search_default_word`
    // （首页胶囊词模型 JSON，BaseMainFrameFragment#mt / HomeFragmentV2#it 写入）
    // 在 b#f 分支①被 fastjson 直填 P5，完全绕过 moss site57/58 —— 首次进搜索页
    // 残留词的源头。置空入参让宿主落入分支②（LiveData → 已被 site57/58 清空），
    // 终态 C8("") 与用户确认正常的「重进」一致。

    private fun installWordsExtra(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_WORDS_EXTRA, SIG_WORDS_EXTRA,
        "[$phase] armed on $DISCOVER_LOADER#b(owner,String,u7u0) before" +
            "（默认词通路短路，搜索框保持为空）",
    ) {
        val loaderCls = Class.forName(DISCOVER_LOADER, false, cl)
        val method = loaderCls.declaredMethods.firstOrNull {
            it.name == "b" && it.parameterTypes.size == 3 &&
                it.parameterTypes[1] == String::class.java
        } ?: return@arm "zki#b(LifecycleOwner,String,u7u0) not resolvable"
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_WORDS_EXTRA, SIG_WORDS_EXTRA))
            .intercept { chain ->
                // 9.20 的装载器把三条默认词来源（stardust extra / blconfig / LiveData 服务）
                // 全收口在 zki#b 一个方法里；开关开启时直接短路，任何一条都不写搜索框。
                if (wordsOn()) null else chain.proceed()
            }
        null
    }

    /**
     * [Proxy] 包装真 handler：`wordsOn()` 时**吞掉 onNext**（回包载荷到不了宿主，
     * 等价上游 protobuf 钩的 STOP_EXECUTION），其余方法（onCompleted/onError 等）原样转发。
     */
    private fun dropOnNextProxy(delegate: Any?, handlerCls: Class<*>): Any? {
        if (delegate == null) return null
        return Proxy.newProxyInstance(
            handlerCls.classLoader ?: SearchPurifyHost::class.java.classLoader,
            arrayOf(handlerCls),
        ) { _, method, args ->
            val forward = { method.invoke(delegate, *(args ?: emptyArray())) }
            when {
                method.declaringClass == Any::class.java -> forward()
                method.name == "onNext" && wordsOn() -> null // 吞掉载荷，onCompleted 照常
                else -> runCatching { forward() }.getOrNull()
            }
        }
    }

    // ---- site 59：热搜 + 发现区块（square 解析器 after 清 SearchSquareType.list） --------

    private fun installSquareBlocks(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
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
        val squareCls = Class.forName(SQUARE_TYPE, false, cl)
        val getType = squareCls.getMethod("getType")
        val setList = squareCls.getMethod("setList", List::class.java)
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_SQUARE, SIG_SQUARE))
            .intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    // ★ 早装后本钩常驻：总闸关闭（早装期 Prefs 未 init 读到默认 false）
                    //   一律视作空集合，清空逻辑零触发。
                    val tokens = if (
                        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK)
                    ) {
                        Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)
                    } else {
                        emptySet()
                    }
                    if (tokens.isNotEmpty() && responseCls.isInstance(result)) {
                        val data = dataField.get(result) as? List<*>
                        var cleared = 0
                        data?.forEach { el ->
                            if (el == null || !squareCls.isInstance(el)) return@forEach
                            val type = getType.invoke(el) as? String
                            if (shouldClearBlock(type, tokens)) {
                                setList.invoke(el, ArrayList<Any?>())
                                cleared++
                            }
                        }
                        if (cleared > 0) {
                            Logger.i("adblock", "search purify square: cleared $cleared block(s)")
                        }
                    }
                }
                result
            }
        null
    }

    // ---- site 60：发现 feed（SearchReferral#getList after 返回空表） ---------------------

    private fun installRecommendFeed(
        xp: XposedInterface,
        cl: ClassLoader,
        phase: String,
    ): Boolean = arm(
        SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED,
        "[$phase] armed on $RECOMMEND_MODEL#getList after（SearchReferral\$Guess 列表清空）",
    ) {
        val modelCls = Class.forName(RECOMMEND_MODEL, false, cl)
        val method = modelCls.getMethod("getList")
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_RECOMMEND_FEED, SIG_RECOMMEND_FEED))
            .intercept { chain ->
                val original = chain.proceed()
                // 两条消费路径（xki#onDataSuccess 渲染发现页 / requestUpdateGuess 回填
                // recommend 区块）都先拿 getList()；返回空表即可同时清空，且不会被回填覆盖。
                if (recommendOn() && original is List<*> && original.isNotEmpty()) {
                    Logger.i("adblock", "search purify: cleared SearchReferral.list (${original.size})")
                    emptyList<Any?>()
                } else {
                    original
                }
            }
        null
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }
}

