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
 * 漫游功能装配…
 *
 * ⚠️ 2026-12-12 编码事故留痕：本文件部分 KDoc 曾在非 UTF-8 编辑中被破坏，
 * 损坏字节已按字节清理成「…」标记（原文**不可恢复**，勿按省略号处补写技术结论）。
 * 代码逻辑不受影响；实现语义以 `docs/技术方案.md` 与各 feature 自身的 KDoc 为准。
 *
 * 已落地：
 * 设置层：[RoamSettings] 8 开关（默认关）+ 红线回归测试…
 * 行为…site1…*抑制直播间自动小…* —…DexKit 字符串锚…
 *   `"live_float_window_is_open"` + `"bundle_key_player_params_controller_enable_live_window_play"`
 *   （ `LiveRoomSetFloatWindowFingerprint` 语义；两串已实测存在…
 *   7.4.0 …classes.dex / classes16 / classes17），命中 `(Z)V` 设定方法后，
 *   开关开启时把入参强制改…false（等价于"跳过调用"）…
 *
 * 批次7（2026-10-15，2026-12-03 合并）：`roam.comment_copy_enhance`（长按自由复制）
 * 落地为 [CopyGuardFeature]（site27..29）——锚点在 7.4.0 全不可用，故等价重建为
 * 框架级剪贴板汇聚点 + 调用栈分类；开关开启时吞掉原写入并弹自由复制框。
 *
 * 批次8…026-10-15）：`playback_speed` …*应用半边**落地…[PlaybackSpeedFeature]
 * （site7）—… `DefaultPlaybackSpeedPatch` 的插桩点…onPrepared 里那…`(F)V`
 * 调用….4.0 对应 `r0.u8`（onPrepared）与 `r0.b(F)V`（更新倍速），用一次性标志把
 * 语义收敛到同一条路径；取证…[PlaybackSpeedPolicy]…
 *
 * 其余 2 个开关（subtitle_save / live_qoe）如实登…MISSED（每个都写明缺什么，不得伪装）…
 * …2026-10-16 评审后：…2 个键在菜单里**已不再出现可点的开关行** —…它们是未实装项，
 *   点开只会写一个没人读的键（僵尸开关）。键、默认值与下面…MISSED 登记都保留，
 *   供「哔哩漫…完整功能清单」对照追溯；等锚点审计完成再一起把行加回菜单…
 * 法律红线永不实现，键空间…[RoamSettingsTest] 回归测试守护…
 */
object RoamFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** live_float …?DexKit 字符串锚点（指纹同源…?.4.0 字节级命中）…?*/
    private const val ANCHOR_LIVE_FLOAT_FLAG = "live_float_window_is_open"
    private const val ANCHOR_LIVE_FLOAT_KEY =
        "bundle_key_player_params_controller_enable_live_window_play"

    /** 净化动态锚点（classes11 dump 实测…?026-10-13）…?*/
    private const val DYN_MOSS = "com.bapis.bilibili.app.dynamic.v2.DynamicMoss"
    private const val DYN_PKG = "com.bapis.bilibili.app.dynamic.v2"

    /** 热门净化锚点（classes12 dump 实测…?026-10-13）…?*/
    private const val POPULAR_MOSS = "com.bapis.bilibili.app.show.popular.v1.PopularMoss"
    private const val POPULAR_PKG = "com.bapis.bilibili.app.show.popular.v1"

    private val liveFloatResolved = AtomicBoolean(false)

    /** install 级幂等守卫（…?`install` 注释：重复进入会让后半段 install 全部跳过）…?*/
    private val installGuard = AtomicBoolean(false)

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

    /** home_filter 解析面首次执行是否已留痕（一次性证据日志）…?*/
    private val homeFilterFirstCall = AtomicBoolean(false)

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ROAM)

    /** 单个漫游开关的生效值（宿主侧读 SP；未存储回落默认）…?*/
    fun toggleEnabled(toggle: RoamToggle): Boolean =
        RoamSettings.effective(
            toggle,
            master = Prefs.bool(Prefs.K_MASTER),
            featureOn = Prefs.bool(Prefs.K_FEAT_ROAM),
            stored = runCatching { Prefs.bool(toggle.key, toggle.default) }.getOrNull(),
        )


    /**
     * home_filter：与去广告同锚点（`BaseTMApiParser` …`(JSONArray)->List` 方法），
     * 但按 [HomeFilterConfig] 的关键词/阈值过滤——两…feature 各自独立挂钩…
     * 由框架按优先级定序（HookRegistry 机制推翻后的正确姿势）…
     * 无任何关键词/阈值配置时过滤器零动作（[HomeFilterConfig.isConfigured]）…
     */
    private fun installHomeFilter(xp: IHookBridge, cl: ClassLoader, appContext: Context) {
        val sig = "roam.home_filter(pegasus-json)"
        runCatching {
            val parser = Class.forName("com.bilibili.pegasus.api.BaseTMApiParser", false, cl)
            val arrCls = Class.forName("com.alibaba.fastjson.JSONArray", false, cl)
            val m = parser.declaredMethods.firstOrNull {
                it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == arrCls &&
                    java.util.List::class.java.isAssignableFrom(it.returnType)
            }
            if (m == null) {
                HookRegistry.register(F, 5, sig, false, false,
                    "no (JSONArray)->List method on BaseTMApiParser")
                return
            }
            val id = HookRegistry.makeId(F, 5, sig)
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    // ★ 2026-12-14 性能：按代次缓存的快照（原来每次重读 20+ SP 键 + 重编正则）。
                    val snapshot = HomeFilterConfig.readCached(appContext)
                    val config = snapshot.config
                    // 2026-10-19 过滤推荐内…*没有总开…*，生效与否只看有没有配置…
                    if (!enabled() || !HomeFilterConfig.isConfigured(config)) {
                        return@intercept chain.proceed()
                    }
                    // ★★ 2026-12-04 修（首页过滤「从未生效」的第二根因）：
                    //   钩点形参是 `com.alibaba.fastjson.JSONArray`（见上面 `arrCls`），
                    //   原实现 `as? org.json.JSONArray` 恒为 null ⇒ 每张卡都直接 proceed，
                    //   整条首页过滤一次都没跑过；而下面仍无条件 `armed = true`，
                    //   报告里看起来是「已装好」。
                    //
                    //   ⚠️ 编译期**没有** fastjson 依赖（它由宿主 ClassLoader 在运行期提供），
                    //   所以不能直接写 `as? com.alibaba.fastjson.JSONArray` —— 会 unresolved。
                    //   这里拿到 `Any`，用 `toString()` 转成 org.json 交给既有判定链，
                    //   回写时用 `arrCls` 反射调 `parseArray(String)`。
                    val fastArr: Any = chain.getArg(0) ?: return@intercept chain.proceed()
                    if (!fastArr.javaClass.name.endsWith("JSONArray")) {
                        return@intercept chain.proceed()
                    }
                    val srcList = runCatching { org.json.JSONArray(fastArr.toString()) }
                        .getOrNull() ?: return@intercept chain.proceed()
                    // 一次性证据：证明这条解析面真的在宿主首屏路径上（armed 只说明装上了）…
                    if (homeFilterFirstCall.compareAndSet(false, true)) {
                        Logger.i(
                            "roam",
                            "home_filter first call n=${srcList.length()} " +
                                "types=${config.filterTypes.size} configured=${HomeFilterConfig.isConfigured(config)}",
                        )
                    }
                    val regexes = snapshot.regexes
                    val out = org.json.JSONArray()
                    var dropped = 0
                    for (i in 0 until srcList.length()) {
                        val item = srcList.optJSONObject(i) ?: continue
                        val facts = HomeFilterConfig.factsFromJson(item)
                        // 顺手攒分区名单（屏蔽分区用勾选列表，…HomeTaxonomy…
                        runCatching { HomeTaxonomy.observeRname(facts.category) }
                        if (!HomeCardFilter.shouldFilter(facts, config, regexes)) {
                            out.put(item) // 新建列表纪律：绝…?in-place 改宿主集…?
                        } else {
                            dropped++
                        }
                    }
                    // 一条短日志：过滤是否真的发生、命中多少张（不记卡片内容）…
                    if (dropped > 0) {
                        Logger.i(
                            "roam",
                            "home_filter dropped=$dropped kept=${out.length()} " +
                                "types=${config.filterTypes.size} kw=${config.titleKeywords.size + config.reasonKeywords.size}",
                        )
                    }
                    // 同上：整页清空会让宿主把这一页判…加载失败"，那就整页放行…
                    if (out.length() == 0 && srcList.length() > 0) {
                        Logger.w("roam", "home_filter would empty the page -> keep original (${srcList.length()})")
                        return@intercept chain.proceed()
                    }
                    // 回写成 fastjson（形参类型），失败则原样放行 —— 绝不给宿主一个类型错的对象
                    val back = runCatching {
                        arrCls.getMethod("parseArray", String::class.java)
                            .invoke(null, out.toString())
                    }.getOrNull() ?: return@intercept chain.proceed()
                    chain.proceed(arrayOf(back))
                }
            HookRegistry.register(F, 5, sig, true, true,
                reason = "home_filter armed on pegasus parser input (zero-action until keywords configured)")
            Logger.i("roam", "home_filter hook installed")
        }.getOrElse {
            HookRegistry.register(F, 5, sig, false, false,
                reason = "install failed: ${it.javaClass.simpleName}")
        }
    }

    /**
     * 关注页过滤（2026-10-22 重写：**只留两项** —…按类型、按关键词）…
     *
     * 依据（`patches/protobuf/hooks/DynListBase.kt#getToRemoveIdxList`）：
     * ```kotlin
     * val cardType = item.cardTypeValue
     * if (typeArray.isNotEmpty() && typeArray.contains(cardType)) { idxList.add(idx); continue }
     * ...
     * val text = item.modulesList.firstNotNullOfOrNull { if (it.hasModuleDesc()) it.moduleDesc.text else null }
     * if (text.shouldBlock(...)) { idxList.add(idx); continue }
     * val orig = extend.origDescList.joinToString("") { it.origText }
     * if (orig.shouldBlock(...)) { idxList.add(idx); continue }
     * ```
     *
     * 本模块：
     * 判定值域…[DynFilterPolicy]（类…= `cardTypeValue` 数字；关键词 = 正文/转发说明文本）；
     * 落点 **两条回包**：`DynamicMoss.dynAll(DynAllReq)` …`DynamicMoss.dynVideo(DynVideoReq)`
     *   （上…`DynAll.kt` / `DynVideo.kt` 正是分别挂这两处）；
     * 红线：新建列表（[ProtoListFilter]）；判定失败不过滤；两项配置全空 = 零动作…
     */
    /** 入口先行模式只装动态页过滤（不装其它漫游功能）。 */
    internal fun installDynFilterOnly(xp: IHookBridge, cl: ClassLoader) {
        installDynFilter(xp, cl)
    }

    /**
     * 入口先行模式只装「杂项」保留项：关闭青少年模式弹窗 + 长按自由复制。
     *
     * 9.21 entryOnly 分支原先只调 [installDynFilterOnly]，`RoamUiBeautify` /
     * `CopyGuardFeature` 都没有安装点 —— 菜单里开关能点，但钩子从未装上。
     *
     * ## 2026-12-04 下线功能清理
     *
     * `install()` 里多处「只有注释、没有 install 调用」的位置不是漏接线，是功能已删除。
     * 完整清单与回退见 `docs/回退/20261204-清理下线功能/`（47 个文件）。
     * 2026-12-13 起 `install()` 本身也已随「只适配 9.21」删除，本段只解释历史空位。
     *
     * **函数体已删、常量保留**：`PlayerExperience.installNoLongPressSpeed`（site13）、
     * `DmPlayerFeature.armAiSubtitle` / `armSegmented` —— 常量仍被 `PlayerExperienceTest` /
     * `DmPlayerPolicyTest` 守护，删了会连带删掉锚点值证据。
     *
     * **刻意保留的"看似字幕相关"文件**：
     * `SubtitleStylePolicy.kt` —— 它的 `parseColor` / `formatColor` / `hsvToHex`
     *   被 `AppearanceScreen` / `ColorWheelDialog` / `UiRenderer` 复用（外观系统的色盘），
     *   不是字幕专用；
     * `DynFilterPolicy.kt` —— 仍被 `RangeRowDecorator` 与 `shouldDropDyn` 引用。
     *
     * 回退：`docs/回退/20261204-清理下线功能/`（47 个文件，`main__` / `test__` 前缀）。
     */
    internal fun installMiscOnly(xp: IHookBridge, cl: ClassLoader) {
        RoamUiBeautify.install(xp, cl)
        CopyGuardFeature.install(xp, cl)
        // 2026-12-11：链接可直接点击（View 面 + Compose 面），钩子内部每次现查开关。
        runCatching { LinkClickableFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "link_clickable install failed", it) }
        // 2026-12-11：长按封面保存封面（首页更多菜单）。
        runCatching { CoverSaveFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "cover_save install failed", it) }
        // 2026-12-29：移除视频满意度调查弹窗（退出播放回到首页卡片上的「您对该视频的内容满意吗？」）。
        runCatching { HomeSatisfactionFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "satisfaction install failed", it) }
        // 2026-12-04：禁用节日主题 = 删空间接口里的 data.common_equip。
        // entryOnly 模式下主 install() 不跑，空间 JSON 通道也就没人装 ——
        // 这里补上 okretro 出口（它的拦截器每次现查开关，改完免重启）。
        runCatching { SpaceOkRetroHook.install(xp, cl) }
        // 2026-12-13：FestivalThemeFeature 已随「只适配 9.21」下线（该类零调用，
        // 9.21 entryOnly 也不跑主 install）。节日主题的字段剥离仍由
        // SpaceJsonPolicy 里的 FestivalThemePolicy 生效。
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
        val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*> ?: return@runCatching false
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
                val add = m.javaClass.methods.firstOrNull {
                    it.parameterCount == 0 && it.name.startsWith("get") &&
                        it.returnType.name.contains("ModuleAdditional", true)
                }?.invoke(m) ?: return@runCatching false
                val hasGoods = add.javaClass.methods.firstOrNull { it.name == "hasGoods" }
                    ?.invoke(add) as? Boolean ?: false
                val hasUp = add.javaClass.methods.firstOrNull { it.name == "hasUp" }
                    ?.invoke(add) as? Boolean ?: false
                val case = runCatching {
                    add.javaClass.methods.firstOrNull { it.name == "getItemCase" }?.invoke(add)?.toString()
                }.getOrNull()
                if (dynGoodsCount.getAndIncrement() < 12) {
                    Logger.i("roam", "dyn additional case=$case goods=$hasGoods up=$hasUp")
                }
                hasGoods || hasUp
            }.getOrDefault(false)
        }
    }.getOrDefault(false)

    private fun dynCardType(item: Any): Int = runCatching {
        (item.javaClass.getMethod("getCardTypeValue").invoke(item) as? Number)?.toInt() ?: 0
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
            val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*> ?: return@runCatching
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { mod.javaClass.getMethod("hasModuleDesc").invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val desc = runCatching { mod.javaClass.getMethod("getModuleDesc").invoke(mod) }.getOrNull()
                    ?: continue
                val text = runCatching { desc.javaClass.getMethod("getText").invoke(desc) as? String }
                    .getOrNull() ?: ""
                sb.append(text)
                // 2026-12-17：9.21 图文卡正文在 moduleDesc.descList[].content（moduleDesc.text 为空）。
                runCatching {
                    val list = desc.javaClass.getMethod("getDescList").invoke(desc) as? List<*> ?: return@runCatching
                    for (d in list) {
                        if (d == null) continue
                        val c = runCatching {
                            d.javaClass.getMethod("getContent").invoke(d) as? String
                        }.getOrNull() ?: continue
                        sb.append(' ').append(c)
                    }
                }
            }
        }
        runCatching {
            val extend = item.javaClass.getMethod("getExtend").invoke(item) ?: return@runCatching
            val origList = runCatching { extend.javaClass.getMethod("getOrigDescList").invoke(extend) }
                .getOrNull() as? List<*> ?: return@runCatching
            for (d in origList) {
                if (d == null) continue
                val t = runCatching { d.javaClass.getMethod("getOrigText").invoke(d) as? String }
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
    private fun dynPromoText(item: Any): String {
        val sb = StringBuilder(dynMatchText(item))
        runCatching {
            val desc = item.javaClass.getMethod("getDesc").invoke(item) as? String
            if (!desc.isNullOrEmpty()) sb.append(' ').append(desc)
        }
        // 2026-12-18：整张动态里所有模块的 proto 子消息都递归取一遍字符串字段
        // （文章卡正文在 moduleDynamic.dynArticle / moduleDesc.descList[].content，
        //  转发卡在 moduleDynamic.dynForward.item，商品/推荐卡在 moduleAdditional…；
        //  逐一枚举分支会一直漏，这里统一递归，深度上限 4、节点上限 300）。
        runCatching {
            val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*>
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
            node.javaClass.methods.filter { it.parameterCount == 0 && it.name.startsWith("get") }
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
                    node.javaClass.getMethod(hasName).invoke(node) as? Boolean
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

        // 2026-12-17：「过滤购物推广动态」——正文/转发说明/视频标题命中购物链接、
        // 外卖券、口令等推广内容时整卡移除（纯逻辑判定见 [DynPromoPolicy]）。
        if (hidePromo) {
            val promoReason = DynPromoPolicy.matchReason(dynPromoText(item))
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

        val dropped = (typesEnabled && DynFilterPolicy.shouldFilterByType(dynCardType(item), types)) ||

            DynFilterPolicy.shouldFilterByKeywords(

                kwRules, dynMatchText(item), dynUserName(item), dynUid(item), dynTopic(item),

            ) ||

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
            val getter = runCatching { reply.javaClass.getMethod("getListList") }.getOrNull()
                ?: return reply
            val rebuilt = ProtoListFilter.refilterProtoList(
                reply, getter, "clearList", "addAllList",
            ) { shouldDrop(it) } ?: return reply
            Logger.i("roam", "dyn personal reply rebuilt with filtered list")
            return rebuilt
        }
        val outer = runCatching { reply.javaClass.getMethod("getDynamicList").invoke(reply) }
            .getOrNull()
        if (dynReplyDiag.compareAndSet(false, true)) {
            runCatching {
                val items = runCatching {
                    outer?.javaClass?.getMethod("getListList")?.invoke(outer) as? List<*>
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
            val getter = runCatching { reply.javaClass.getMethod("getDynamicList") }.getOrNull()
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
            outer.javaClass.getMethod("toBuilder").invoke(outer)!!.javaClass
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
        val getter = runCatching { outer.javaClass.getMethod("getListList") }.getOrNull()
            ?: return reply
        val filteredOuter = ProtoListFilter.refilterProtoList(
            outer, getter, "clearList", "addAllList",
        ) { shouldDrop(it) } ?: return reply
        // ★★ 2026-10-22 关键：`refilterProtoList` 返回的是**重建后的 DynamicList**…
        //    必须把它写回外层回包（`DynAllReply.setDynamicList(...)`），否则宿主拿到的仍是原列表…
        //    这里把「外层消息」整个换成过滤后的版本，再把外层写回回包…
        val replyBuilder = runCatching {
            reply.javaClass.getMethod("toBuilder").invoke(reply)!!
        }.getOrNull() ?: return reply
        val setter = runCatching {
            replyBuilder.javaClass.methods.firstOrNull {
                it.name == "setDynamicList" && it.parameterCount == 1 &&
                    it.parameterTypes[0].isInstance(filteredOuter)
            }
        }.getOrNull() ?: return reply
        val rebuilt = runCatching {
            setter.invoke(replyBuilder, filteredOuter)
            replyBuilder.javaClass.getMethod("build").invoke(replyBuilder)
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
            val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*>
                ?: return@runCatching
            for (mod in modules) {
                if (mod == null) continue
                if (duration == null || view == null) {
                    val hasDyn = runCatching {
                        mod.javaClass.getMethod("hasModuleDynamic").invoke(mod) == true
                    }.getOrDefault(false)
                    if (hasDyn) {
                        val dyn = runCatching { mod.javaClass.getMethod("getModuleDynamic").invoke(mod) }
                            .getOrNull()
                        val arch = dyn?.let {
                            runCatching {
                                if (it.javaClass.getMethod("hasDynArchive").invoke(it) == true) {
                                    it.javaClass.getMethod("getDynArchive").invoke(it)
                                } else {
                                    null
                                }
                            }.getOrNull()
                        }
                        if (arch != null) {
                            if (duration == null) {
                                duration = runCatching {
                                    (arch.javaClass.getMethod("getDuration").invoke(arch) as? Number)?.toLong()
                                }.getOrNull()
                            }
                            if (view == null) {
                                view = runCatching {
                                    (arch.javaClass.getMethod("getView").invoke(arch) as? Number)?.toLong()
                                }.getOrNull()
                            }
                        }
                    }
                }
                if (reply == null) {
                    val stat = runCatching {
                        if (mod.javaClass.getMethod("hasModuleStat").invoke(mod) == true) {
                            mod.javaClass.getMethod("getModuleStat").invoke(mod)
                        } else {
                            null
                        }
                    }.getOrNull()
                    if (stat != null) {
                        reply = runCatching {
                            (stat.javaClass.getMethod("getReply").invoke(stat) as? Number)?.toLong()
                        }.getOrNull()
                        like = runCatching {
                            (stat.javaClass.getMethod("getLike").invoke(stat) as? Number)?.toLong()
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
            val extend = item.javaClass.getMethod("getExtend").invoke(item) ?: return@runCatching null
            (extend.javaClass.getMethod("getOrigName").invoke(extend) as? String)?.takeIf { it.isNotEmpty() }
        }.getOrNull()
        if (fromExtend != null) return fromExtend
        return runCatching {
            val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*>
                ?: return@runCatching null
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { mod.javaClass.getMethod("hasModuleAuthor").invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val author = runCatching { mod.javaClass.getMethod("getModuleAuthor").invoke(mod) }
                    .getOrNull() ?: continue
                val user = runCatching { author.javaClass.getMethod("getAuthor").invoke(author) }
                    .getOrNull() ?: continue
                val name = runCatching { user.javaClass.getMethod("getName").invoke(user) as? String }
                    .getOrNull()
                if (!name.isNullOrEmpty()) return@runCatching name
            }
            null
        }.getOrNull()
    }

    /** UP …?UID：`extend.uid` …?回落 `modules[].moduleAuthor.mid`（同 [dynUserName] 的理由）…?*/
    private fun dynUid(item: Any): Long? {
        val fromExtend = runCatching {
            val extend = item.javaClass.getMethod("getExtend").invoke(item) ?: return@runCatching null
            (extend.javaClass.getMethod("getUid").invoke(extend) as? Number)?.toLong()
        }.getOrNull()
        if (fromExtend != null && fromExtend > 0) return fromExtend
        return runCatching {
            val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*>
                ?: return@runCatching null
            for (mod in modules) {
                if (mod == null) continue
                val has = runCatching { mod.javaClass.getMethod("hasModuleAuthor").invoke(mod) == true }
                    .getOrDefault(false)
                if (!has) continue
                val author = runCatching { mod.javaClass.getMethod("getModuleAuthor").invoke(mod) }
                    .getOrNull() ?: continue
                val mid = runCatching { (author.javaClass.getMethod("getMid").invoke(author) as? Number)?.toLong() }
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
        val modules = item.javaClass.getMethod("getModulesList").invoke(item) as? List<*>
            ?: return@runCatching null
        for (mod in modules) {
            if (mod == null) continue
            val has = runCatching { mod.javaClass.getMethod("hasModuleTopic").invoke(mod) == true }
                .getOrDefault(false)
            if (!has) continue
            val topic = runCatching { mod.javaClass.getMethod("getModuleTopic").invoke(mod) }.getOrNull()
                ?: continue
            val name = runCatching { topic.javaClass.getMethod("getName").invoke(topic) as? String }
                .getOrNull()
            if (!name.isNullOrEmpty()) return@runCatching name
        }
        null
    }.getOrNull()

    /**
     * 热门净化三件套（哔哩漫…B 类批1…026-10-13）：
     * `PopularMoss.list(PopularResultReq) -> PopularReply`（同步重载，classes12
     * dump 实测；items 元素…`app.card.v1.Card`）。按 `roam.hot.items` 配置
     * 过滤 `Card.getItemCase()` …ItemCase 名：
     * `topbar` …`POPULAR_TOP_ENTRANCE`（热门顶栏）
     * `topic`  …`HOT_TOPIC`（热门话题）
     * `follow` …`RCMD_ONE_ITEM`（推荐关注单…—…卡型对应关系为静态推断，
     *   真机日志待验；判错的影响是多…漏滤一张卡，不崩溃…
     * 异步 (Req, MossResponseHandler) 递回路径未验，先不钩（同 site8/site17 纪律）…
     * 红线：新建列表（[ProtoListFilter]）；枚举读取失败一律不过滤；配置空 = 零动作…
     */
    private fun installHotFilter(xp: IHookBridge, cl: ClassLoader) {
        val sig = "roam.hot_filter(PopularMoss.list)"
        val items = Prefs.string(Prefs.K_ROAM_HOT_ITEMS)
            .split(',', '，', '\n', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (items.isEmpty()) {
            HookRegistry.register(F, 9, sig, true, false, reason = "no hot items configured")
            return
        }
        val cases = buildSet {
            if ("topbar" in items) add("POPULAR_TOP_ENTRANCE")
            if ("topic" in items) add("HOT_TOPIC")
            if ("follow" in items) add("RCMD_ONE_ITEM")
        }
        val ok = runCatching {
            val moss = Class.forName(POPULAR_MOSS, false, cl)
            val reqCls = Class.forName("$POPULAR_PKG.PopularResultReq", false, cl)
            val replyCls = Class.forName("$POPULAR_PKG.PopularReply", false, cl)
            val m = moss.getDeclaredMethod("list", reqCls)
            val getItems = replyCls.getDeclaredMethod("getItemsList")
            val id = HookRegistry.makeId(F, 9, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed() ?: return@intercept null
                    ProtoListFilter.refilterProtoList(
                        r, getItems, "clearItems", "addAllItems",
                    ) { item -> item != null && hotCaseIn(item, cases) } ?: r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 9, sig, resolved = true, armed = ok,
            reason = if (ok) "popular list filtered by items=$items cases=$cases"
            else "PopularMoss.list reflection failed",
        )
        Logger.i("roam", "hot_filter installed ok=$ok items=$items")
    }

    /** Card$ItemCase 枚举名是否命中配置集；失败一律不过滤…?*/
    private fun hotCaseIn(item: Any, cases: Set<String>): Boolean = runCatching {
        val t = item.javaClass.getMethod("getItemCase").invoke(item)
        val name = (t as? Enum<*>)?.name
        name != null && name in cases
    }.getOrDefault(false)

    /**
     * 后台解析直播间小窗设定方法并挂钩…
     * DexKit 查询必须离开主线程（§3.2.3）…
     */
    private fun resolveLiveFloatAsync(xp: IHookBridge, cl: ClassLoader) {
        Thread({
            val sig = "live.float.setWindow(Z)V"
            val method = runCatching {
                DexWarmUp.awaitReady(8000L)
                val bridge = DexWarmUp.bridgeOrNull()
                if (bridge == null) {
                    Logger.w("roam", "dexkit bridge unavailable, live_float unresolved")
                    null
                } else {
                    bridge.findMethod(
                        FindMethod.create().matcher(
                            MethodMatcher.create().usingStrings(ANCHOR_LIVE_FLOAT_KEY, ANCHOR_LIVE_FLOAT_FLAG)
                        )
                    ).firstOrNull()?.getMethodInstance(cl)
                }
            }.getOrElse {
                Logger.w("roam", "live_float resolve failed: ${it.javaClass.simpleName}")
                null
            }

            liveFloatResolved.set(true)
            if (method == null) {
                HookRegistry.register(F, 1, sig, false, false,
                    "DexKit found no method carrying both live-float strings")
                return@Thread
            }
            if (method.parameterTypes.size != 1 ||
                method.parameterTypes[0] != Boolean::class.javaPrimitiveType
            ) {
                HookRegistry.register(F, 1, sig, false, false,
                    "resolved method signature mismatch: ${method}")
                return@Thread
            }

            val armed = runCatching {
                xp.hook(method)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 1, sig))
                    .intercept { chain ->
                        if (enabled() && toggleEnabled(RoamToggle.LIVE_FLOAT)) {
                            // 强制 false = "跳过开启小窗调…的运行时等价
                            chain.proceed(arrayOf(false))
                        } else {
                            chain.proceed()
                        }
                    }
                true
            }.getOrElse {
                Logger.w("roam", "live_float hook failed: ${it.javaClass.simpleName}")
                false
            }
            HookRegistry.register(F, 1, sig, true, armed,
                reason = if (armed) "auto float suppressed when toggle on (arg forced false)"
                else "hook() rejected by framework")
            Logger.i("roam", HookRegistry.report())
        }, "bilipnp-roam").apply { isDaemon = true }.start()
    }

    /**
     * playback_speed「记忆」半边：3 个字符串锚点….4.0 字节级命中：
     * choose-speed / option-more …classes4/classes10；full-more …classes4）…
     * 命中 `(F)V` 方法（速度），after 读取入参并以 raw-bits Long …SP…
     * `MenuService$createSpeed$1` + `theseus-united` 锚点…7.4.0 不存在（实测），
     * 对应路径如实 MISSED…
     */
    private fun resolvePlaybackSpeedAsync(xp: IHookBridge, cl: ClassLoader) {
        val anchors = listOf(
            "player.player.choose-speed.0.player",
            "player.player.option-more.speed.player",
            "player.player.full-more.speed.player",
        )
        Thread({
            DexWarmUp.awaitReady(8000L)
            val bridge = DexWarmUp.bridgeOrNull()
            if (bridge == null) {
                anchors.forEach { a ->
                    HookRegistry.register(F, 2, a, false, false, "dexkit bridge unavailable")
                }
                HookRegistry.register(F, 2, "MenuService\$createSpeed\$1", false, false,
                    "anchor strings absent on 7.4.0 (verified)")
                return@Thread
            }
            for (anchor in anchors) {
                val m = runCatching {
                    bridge.findMethod(
                        FindMethod.create().matcher(
                            MethodMatcher.create().usingStrings(anchor)
                        )
                    ).firstOrNull()?.getMethodInstance(cl)
                }.getOrNull()
                if (m == null) {
                    HookRegistry.register(F, 2, anchor, false, false, "no method carries this string")
                    continue
                }
                if (m.parameterTypes.size != 1 || m.parameterTypes[0] != Float::class.javaPrimitiveType) {
                    HookRegistry.register(F, 2, anchor, false, false,
                        "signature mismatch: $m")
                    continue
                }
                val armed = runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, 2, anchor))
                        .intercept { chain ->
                            val speed = (chain.getArg(0) as? Float) ?: 0f
                            val r = chain.proceed()
                            if (enabled() && toggleEnabled(RoamToggle.PLAYBACK_SPEED) && speed > 0f) {
                                runCatching {
                                    Prefs.applyRemote(
                                        Prefs.K_ROAM_PLAYBACK_SPEED_VALUE,
                                        java.lang.Float.floatToRawIntBits(speed).toLong(),
                                    )
                                }
                            }
                            r
                        }
                    true
                }.getOrElse { false }
                HookRegistry.register(F, 2, anchor, true, armed,
                    reason = if (armed) "speed selection remembered (raw-bits Long in SP)"
                    else "hook() rejected by framework")
            }
            // MenuService 路径：锚点串…7.4.0 缺失（实…NOT FOUND…
            HookRegistry.register(F, 2, "MenuService\$createSpeed\$1", false, false,
                reason = "anchor strings absent on 7.4.0 (verified)")
            Logger.i("roam", HookRegistry.report())
        }, "bilipnp-roam-speed").apply { isDaemon = true }.start()
    }
}
