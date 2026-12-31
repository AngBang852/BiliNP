package com.bilipnp.app.feature.adblock

import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.ProtoListFilter
import com.bilipnp.app.feature.roam.HiddenGateFeature
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * 去广告/净化 · 「推荐流 / 详情页 / 更新弹窗」域（2026-12-31 第二轮：从 1216 行的 AdblockSites 按域拆出）。
 *
 * 成员：site1RelatesList / site2RelatesFeedList / site3ViewReplyCm / site7ViewUniteMissed /
 * site8UpperAdViews / site9PegasusParser / site12Honor / site13LiveOrder / site18ViewReplyExtras /
 * site20RemoveCmdDms / site21BlockUpdate，锚点常量（VIEW_REPLY / RELATES_FEED_REPLY / RELATE /
 * AD_ABS_VIEW / UPPER_HOLDER / NESTED_HOLDER / PEGASUS_PARSER / FASTJSON_ARRAY）与工具
 * （relateTitleFilter / findAdAbsView / replace / filterList / filterAfter / runIsLegacyAd /
 * isJsonAd / collapseAdView）。
 *
 * 由 [AdblockSites.install] 按原顺序逐个调用（siteComments / site19 夹在 site13 与 site18 之间，顺序不动）。
 */
internal object AdblockFeedHooks {

    private const val F = AdblockSplash.F

    private const val VIEW_REPLY = "com.bapis.bilibili.app.view.v1.ViewReply"
    private const val RELATES_FEED_REPLY = "com.bapis.bilibili.app.view.v1.RelatesFeedReply"
    private const val RELATE = "com.bapis.bilibili.app.view.v1.Relate"
    private const val AD_ABS_VIEW = "com.bilibili.ad.adview.AdAbsView" // ★ 9.20.0：旧 com.bilibili.adcommon.biz.AdAbsView 消失
    private const val UPPER_HOLDER = "com.bilibili.ad.adview.videodetail.upper.VideoUpperAdViewHolder"
    private const val NESTED_HOLDER = "com.bilibili.ad.adview.videodetail.upper.nested.AdNestedUpperHolder"
    private const val PEGASUS_PARSER = "com.bilibili.pegasus.api.BaseTMApiParser"

    private const val FASTJSON_ARRAY = "com.alibaba.fastjson.JSONArray"

    private fun relateTitleFilter(): ((String?) -> Boolean)? {
    // 「按关键词过滤（视频下方推荐）」已删除。
        return null
    }

    fun site1RelatesList(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#getRelatesList"
        val promoOn = Prefs.bool(Prefs.K_ADBLOCK_RELATE_PROMO, true)
        val kw = relateTitleFilter()
        // 「移除视频下方所有内容」模式
        val relateMode = AdFilter.normalizeRelateMode(Prefs.string(Prefs.K_ROAM_RELATE_MODE, "off"))
        // 过滤优先级：nothing > only_av > relateMode（nothing 清空全部）。
        // 「仅UP主投稿视频 / 移除所有内容」已删除，不再读取旧配置。
        val sweepAll = relateMode == "nothing"
        val avOnly = !sweepAll && relateMode == "only_av"
        val ok = runCatching blk@{
            val reply = Class.forName(VIEW_REPLY, false, cl)
            val relate = Class.forName(RELATE, false, cl)
            val hasCm = relate.getDeclaredMethod("hasCm")
            val getGoto = if (promoOn || avOnly) runCatching {
                relate.getDeclaredMethod("getGoto")
            }.getOrNull() else null
            // 联动开关开着但 getTitle 反射不到 ⇒ 关键词维度静默不上（宁漏勿误杀）
            val getTitle = if (kw != null) runCatching {
                relate.getDeclaredMethod("getTitle")
            }.getOrNull() else null
            val m = reply.getDeclaredMethod("getRelatesList")
            val id = HookRegistry.makeId(F, 1, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    if (sweepAll) {
                        // 清空全部推荐：新建空列表，绝不动宿主原集合（行为红线 1）
                        return@intercept emptyList<Any?>()
                    }
                    val filtered = filterAfter(r) { item ->
                        runCatching {
                            if (hasCm.invoke(item) == true) return@runCatching true
                            if (kw != null && getTitle != null) {
                                val t = getTitle.invoke(item) as? String
                                if (kw(t)) return@runCatching true
                            }
                            val g = getGoto?.invoke(item) as? String
                            if (avOnly) {
                                // 只保留普通视频（goto=av，宁漏勿误杀：取不到 goto 就保留）
                                return@runCatching g != null && g != "av"
                            }
                            g != null && AdFilter.isPromoGoto(g)
                        }.getOrDefault(false)
                    }
                    filtered
                }
            true
        }.getOrElse { false }
        val kwWhy = when {
            kw == null -> ""
            ok -> " + home title keywords"
            else -> " (keyword relay failed: getTitle not found)"
        }
        val modeWhy = when {
            sweepAll -> " + relate=wipeAll"
            avOnly -> " + relate=only_av"
            else -> ""
        }
        val why = when {
            !ok -> "getRelatesList not found"
            promoOn -> "legacy relates filtered by hasCm + promo goto (game/course/cheese/mall)$kwWhy$modeWhy"
            else -> "legacy relates filtered by hasCm (promo filter disabled by config)$kwWhy$modeWhy"
        }
        HookRegistry.register(F, 1, sig, resolved = true, armed = ok, reason = why)
    }

    fun site2RelatesFeedList(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$RELATES_FEED_REPLY#getListList"
        val kw = relateTitleFilter()
        val ok = runCatching blk@{
            val feed = Class.forName(RELATES_FEED_REPLY, false, cl)
            val relate = Class.forName(RELATE, false, cl)
            val hasCm = relate.getDeclaredMethod("hasCm")
            val getTitle = if (kw != null) runCatching {
                relate.getDeclaredMethod("getTitle")
            }.getOrNull() else null
            val m = feed.getDeclaredMethod("getListList")
            val id = HookRegistry.makeId(F, 2, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    filterAfter(r) { item ->
                        runCatching {
                            if (runIsLegacyAd(item, hasCm)) return@runCatching true
                            if (kw != null && getTitle != null) {
                                val t = getTitle.invoke(item) as? String
                                if (kw(t)) return@runCatching true
                            }
                            false
                        }.getOrDefault(false)
                    }
                }
            true
        }.getOrElse { false }
        val kwWhy = when {
            kw == null -> ""
            ok -> " + home title keywords"
            else -> " (keyword relay failed: getTitle not found)"
        }
        HookRegistry.register(F, 2, sig, resolved = true, armed = ok,
            reason = if (ok) "relates feed filtered by hasCm$kwWhy" else "getListList not found")
    }

    fun site3ViewReplyCm(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#cm-constants"
        var armed = 0
        val errors = mutableListOf<String>()
        runCatching {
            val reply = Class.forName(VIEW_REPLY, false, cl)
            val anyCls = Class.forName("com.google.protobuf.Any", false, cl)
            val emptyAny = anyCls.getDeclaredMethod("getDefaultInstance").invoke(null)

            fun const(name: String, value: Any?): Boolean = runCatching {
                replace(xp, F, 3, "$sig#$name", reply.getDeclaredMethod(name)) { value }
                true
            }.getOrElse { false }

            if (const("getCmsList", emptyList<Any>())) armed++
            else errors += "getCmsList"
            if (const("getCmsCount", 0)) armed++
            else errors += "getCmsCount"
            if (const("hasCmUnderPlayer", false)) armed++
            else errors += "hasCmUnderPlayer"
            if (const("getCmUnderPlayer", emptyAny)) armed++
            else errors += "getCmUnderPlayer"
        }.onFailure { errors += it.javaClass.simpleName }

        HookRegistry.register(F, 3, sig, resolved = true, armed = armed == 4,
            reason = if (armed == 4) "4 CM constants neutralized" else "armed $armed/4, missing=${errors.joinToString(",")}")
    }

    fun site7ViewUniteMissed() {
        HookRegistry.register(F, 7, "com.bapis.bilibili.app.viewunite.v1.CM", resolved = false, armed = false,
            reason = "viewunite package has 0 descriptors on 7.4.0 (audit A5); RelatesFeedReply/RelateCard/CM all absent")
    }

    fun site8UpperAdViews(xp: IHookBridge, cl: ClassLoader) {
        val sig = "upper-ad-views"
        // ★ 9.20.0 适配（dexsql dataset-2 实测）：
        //   旧门控 AdAbsView.M() 在新版不存在（AdAbsView 已 Kotlin 化，没有任何无参方法）；
        //   替代：类在位即通过，根 View 用同形状的 getAdRoot()Landroid/view/View;。
        //   holder 的绑定完成回调在 9.20 是 A()V（旧 a0()V）。
        val adAbsCls = runCatching { Class.forName(AD_ABS_VIEW, false, cl) }.getOrNull()
        if (adAbsCls == null) {
            HookRegistry.register(F, 8, sig, resolved = false, armed = false,
                reason = "9.20: $AD_ABS_VIEW not found")
            return
        }
        val rootGetter = runCatching { adAbsCls.getMethod("getAdRoot") }.getOrNull()
        if (rootGetter == null) {
            HookRegistry.register(F, 8, sig, resolved = false, armed = false,
                reason = "9.20: AdAbsView#getAdRoot() not found")
            return
        }
        var armed = 0
        for ((cls, name) in listOf(UPPER_HOLDER to "A", NESTED_HOLDER to "A")) {
            val ok = runCatching {
                val holder = Class.forName(cls, false, cl)
                val m = holder.getDeclaredMethod(name)
                val id = HookRegistry.makeId(F, 8, "$cls#$name")
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            // ★★ 2026-12-04 修：`getAdRoot` 声明在 `AdAbsView` 上，而
                            //   `chain.thisObject` 是 **holder**（`VideoUpperAdViewHolder` /
                            //   `AdNestedUpperHolder`），两者没有继承关系 ⇒ 原来
                            //   `rootGetter.invoke(chain.thisObject)` 必抛
                            //   `IllegalArgumentException` 被 runCatching 吞掉，
                            //   site8「折叠广告位」**一次都没真正执行过**（只剩两条空钩子）。
                            //   现在从 holder 的 itemView 子树里找真正的 AdAbsView 实例再调。
                            val adAbs = findAdAbsView(chain.thisObject, adAbsCls)
                            if (adAbs != null) {
                                val root = rootGetter.invoke(adAbs)
                                if (root is View) collapseAdView(root)
                            }
                        }
                        r
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }
        HookRegistry.register(F, 8, sig, resolved = true, armed = armed > 0,
            reason = "holders collapsed: $armed/2 (bind-finish GONE, no global setVisibility hook)")
    }

    /**
     * 在 holder 的 `itemView` 子树里找第一个 `AdAbsView` 实例（找不到返回 null）。
     *
     * site8 的 holder（`VideoUpperAdViewHolder` / `AdNestedUpperHolder`）**本身不是**
     * `AdAbsView` —— 真正的实例是它 itemView 里的某个子 View，所以不能直接对 holder
     * 调 `getAdRoot`（见 [site8UpperAdViews] 的注释）。
     */

    private fun findAdAbsView(holder: Any?, adAbsCls: Class<*>): Any? {
        val itemView = runCatching {
            com.bilipnp.app.feature.compat.CompatReflect.getField(holder, "itemView") as? View
        }.getOrNull() ?: return null
        val queue = ArrayDeque<View>()
        queue.add(itemView)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 256) {
            val v = queue.removeFirst()
            if (adAbsCls.isInstance(v)) return v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    // ---- site 9：Pegasus 解析器原始 JSON 入参过滤 -----------------------------------


    fun site9PegasusParser(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$PEGASUS_PARSER#json-input"
        val ok = runCatching blk@{
            // ★ 2026-11-26 9.20：旧 `com.bilibili.pegasus.api.BaseTMApiParser` 整类消失
            //   （只剩 `$doHandleData$1` 内部类），实际 JSON→BasicIndexItem 解析器是
            //   默认包里的 `rgf`：`rgf#a(JSONArray)ArrayList`（`lso2#b(ResponseBody)` 里调用）。
            //   先认 9.20 的 rgf，再回退旧类名（旧宿主仍可用）。
            val parser = runCatching { Class.forName("rgf", false, cl) }.getOrNull()
                ?: Class.forName(PEGASUS_PARSER, false, cl)
            val arrCls = Class.forName(FASTJSON_ARRAY, false, cl)
            val ctor: Constructor<*> = arrCls.getDeclaredConstructor()
            ctor.isAccessible = true
            var hit = false
            for (m in parser.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size == 1 && pts[0] == arrCls && List::class.java.isAssignableFrom(m.returnType)) {
                    val id = HookRegistry.makeId(F, 9, "${parser.name}#${m.name}(jsonArray)")
                    xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val src = chain.getArg(0) as? List<*>
                            val filtered = src?.let { filterList(it) { item -> item != null && isJsonAd(item) } }
                            if (filtered != null) {
                                val replacement = ctor.newInstance()
                                @Suppress("UNCHECKED_CAST")
                                (replacement as MutableList<Any?>).addAll(filtered)
                                chain.proceed(arrayOf(replacement))
                            } else {
                                chain.proceed()
                            }
                        }
                    hit = true
                    break // 只钩第一个匹配签名的方法
                }
            }
            hit
        }.getOrElse { false }
        HookRegistry.register(F, 9, sig, resolved = true, armed = ok,
            reason = if (ok) "pegasus raw-json ads filtered on parser input (rgf#a / legacy BaseTMApiParser)" else "no (JSONArray)->List method on parser")
    }

    // ---- site 10：Pegasus brpc 转换器（入参过滤 + 输出过滤） ------------------------




    fun site12Honor(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#hasHonor"
        if (!Prefs.bool(Prefs.K_ADBLOCK_HONOR, true)) {
            HookRegistry.register(F, 12, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val m = Class.forName(VIEW_REPLY, false, cl).getDeclaredMethod("hasHonor")
            replace(xp, F, 12, sig, m) { false }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 12, sig, resolved = true, armed = ok,
            reason = if (ok) "honor hidden (hasHonor -> false)" else "hasHonor() not found")
    }

    // ---- site 13：屏蔽直播预约（2026-10-13） ----------------------
    // 锚点实测：ViewReply.hasLiveOrderInfo() + LiveOrderInfo 在 view/v1（classes12）。


    fun site13LiveOrder(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#hasLiveOrderInfo"
        if (!Prefs.bool(Prefs.K_ADBLOCK_LIVE_ORDER, true)) {
            HookRegistry.register(F, 13, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val m = Class.forName(VIEW_REPLY, false, cl).getDeclaredMethod("hasLiveOrderInfo")
            replace(xp, F, 13, sig, m) { false }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 13, sig, resolved = true, armed = ok,
            reason = if (ok) "live order hidden (hasLiveOrderInfo -> false)" else "hasLiveOrderInfo() not found")
    }

    // ---- site 18：ViewReply 扩展净化（批1，2026-10-14） -----------------------------
    // 三维度：
    //   - 屏蔽评论引导：getLikeCustom().clearLikeComment() + getReplyPreface().clearBadgeType()
    //     （ViewReply 自身字段；反射缺失即跳过该维度）
    //   - 移除视频下方的分集列表：hasUgcSeason -> false（site12 同款 proto3 has+get 语义）
    //   - 移除UP大会员标识：getOwnerExt().getVip().clearLabel()


    fun site18ViewReplyExtras(xp: IHookBridge, cl: ClassLoader) {
        val guideOn = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_GUIDE, false)
        // 「移除视频下方的分集列表」已删除。
        val seasonRaw = false
        val vipLabelRaw = Prefs.bool(Prefs.K_ADBLOCK_RM_UP_VIP_LABEL, false)
        // 分集列表与UP大会员标识都在 `hidden && 该项开关` 的门控里，
        // 见 HiddenGatePolicy.GATED。评论引导不受此门控。
        val seasonOn = HiddenGateFeature.gate(seasonRaw)
        val vipLabelOn = HiddenGateFeature.gate(vipLabelRaw)
        val gateBlocked = buildList {
            if (seasonRaw && !seasonOn) add("rm_ugc_season")
            if (vipLabelRaw && !vipLabelOn) add("rm_up_vip_label")
        }.joinToString(",")
        val sig = "$VIEW_REPLY#extras"
        if (!guideOn && !seasonOn && !vipLabelOn) {
            HookRegistry.register(F, 18, sig, resolved = true, armed = false,
                reason = if (gateBlocked.isEmpty()) "disabled by config"
                else "blocked by hidden gate: $gateBlocked (hidden && 该项)")
            return
        }
        val done = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        runCatching {
            val reply = Class.forName(VIEW_REPLY, false, cl)

            if (guideOn) {
                // 评论引导：点赞引导 + 头像badge（方法缺失=7.4.0 无此字段，如实 skip）
                var g = 0
                runCatching {
                    val likeCustom = reply.getDeclaredMethod("getLikeCustom")
                    val clearLike = runCatching {
                        Class.forName(likeCustom.returnType.name, false, cl).getDeclaredMethod("clearLikeComment")
                    }.getOrNull()
                    val id = HookRegistry.makeId(F, 18, "$sig#likeCustom")
                    xp.hook(likeCustom).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val r = chain.proceed()
                            if (clearLike != null) runCatching { clearLike.invoke(r) }
                            r
                        }
                    g++
                }
                runCatching {
                    val preface = reply.getDeclaredMethod("getReplyPreface")
                    val clearBadge = runCatching {
                        Class.forName(preface.returnType.name, false, cl).getDeclaredMethod("clearBadgeType")
                    }.getOrNull()
                    val id = HookRegistry.makeId(F, 18, "$sig#replyPreface")
                    xp.hook(preface).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val r = chain.proceed()
                            if (clearBadge != null) runCatching { clearBadge.invoke(r) }
                            r
                        }
                    g++
                }
                if (g > 0) done += "comment_guide($g/2)" else skipped += "comment_guide"
            }

            if (seasonOn) {
                val ok = runCatching vip@{
                    replace(xp, F, 18, "$sig#hasUgcSeason", reply.getDeclaredMethod("hasUgcSeason")) { false }
                    true
                }.getOrDefault(false)
                if (ok) done += "ugc_season" else skipped += "ugc_season"
            }

            if (vipLabelOn) {
                val ok = runCatching vip@{
                    val getOwnerExt = reply.getDeclaredMethod("getOwnerExt")
                    val vipGetter = runCatching {
                        getOwnerExt.returnType.let { Class.forName(it.name, false, cl).getDeclaredMethod("getVip") }
                    }.getOrNull() ?: return@vip false
                    val clearLabel = runCatching {
                        vipGetter.returnType.let { Class.forName(it.name, false, cl).getDeclaredMethod("clearLabel") }
                    }.getOrNull() ?: return@vip false
                    val id = HookRegistry.makeId(F, 18, "$sig#upVipLabel")
                    xp.hook(getOwnerExt).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val ext = chain.proceed()
                            val vip = runCatching { vipGetter.invoke(ext) }.getOrNull()
                            if (vip != null) runCatching { clearLabel.invoke(vip) }
                            ext
                        }
                    true
                }.getOrDefault(false)
                if (ok) done += "up_vip_label" else skipped += "up_vip_label"
            }
        }

        HookRegistry.register(F, 18, sig, resolved = true, armed = done.isNotEmpty(),
            reason = when {
                done.isEmpty() -> "all dims skipped/missing: ${skipped.joinToString(",")}"
                skipped.isEmpty() -> "armed: ${done.joinToString(",")}"
                else -> "armed: ${done.joinToString(",")}; skipped: ${skipped.joinToString(",")}"
            })
    }

    // ---- site 19：评论关键词搜索行内链接（批1，2026-10-14） -------------------------
    // reply.v1.Content.internalGetUrls 的 Map 结果里删掉
    // getAppUrlSchema().startsWith("bilibili://search?from=appcommentline_search") 的项。
    // 7.4.0 内部 Map 就是普通 Map，直接按键值前缀删（proto MapField 可变底层表）。


    // ---- site 20：移除视频浮窗（批1，2026-10-14） -----------------------------------
    // ViewMoss.viewProgress 之后 result.clearDm() +
    // result.getVideoGuide().clearContractCard()。7.4.0 ViewMoss.viewProgress 引用实测在
    // （dump c2/c4/c11/c13）；DmMoss(dm.v1) 7.4.0 无 → 只做 viewProgress 通道。

    fun site20RemoveCmdDms(xp: IHookBridge, cl: ClassLoader) {
        val viewMoss = "com.bapis.bilibili.app.view.v1.ViewMoss"
        val sig = "$viewMoss#viewProgress"
        val cmdDmsRaw = Prefs.bool(Prefs.K_ADBLOCK_RM_CMD_DMS, false)
        if (!HiddenGateFeature.gate(cmdDmsRaw)) {
            HookRegistry.register(F, 20, sig, resolved = true, armed = false,
                reason = if (cmdDmsRaw) "blocked by hidden gate: rm_cmd_dms (hidden && 该项)"
                else "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val moss = Class.forName(viewMoss, false, cl)
            val req = Class.forName("com.bapis.bilibili.app.view.v1.ViewProgressReq", false, cl)
            val m = moss.getDeclaredMethod("viewProgress", req)
            val replyCls = m.returnType.let { Class.forName(it.name, false, cl) }
            val getVideoGuide = runCatching { replyCls.getDeclaredMethod("getVideoGuide") }.getOrNull()
            val clearDm = runCatching { replyCls.getDeclaredMethod("clearDm") }.getOrNull()
            val clearContractCard = getVideoGuide?.let { vg ->
                runCatching {
                    Class.forName(vg.returnType.name, false, cl).getDeclaredMethod("clearContractCard")
                }.getOrNull()
            }
            if (clearDm == null && clearContractCard == null) return@blk false
            val id = HookRegistry.makeId(F, 20, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed() ?: return@intercept null
                    if (clearDm != null) runCatching { clearDm.invoke(r) }
                    if (clearContractCard != null) {
                        val guide = runCatching { getVideoGuide.invoke(r) }.getOrNull()
                        if (guide != null) runCatching { clearContractCard.invoke(guide) }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 20, sig, resolved = true, armed = ok,
            reason = if (ok) "video floating cmd-dm/contract card cleared" else "ViewMoss.viewProgress anchor not found")
    }

    // ---- site 21：禁止App检查更新（批1，2026-10-14；2026-12-03 补 9.21 锚点） --------
    // 9.21 实测（_scratch/host921/dex/classes30.dex）：
    // `tv.danmaku.bili.update.utils.RuntimeHelper` 仍有
    //   addInstallCheckDialog(Context,Runnable): Unit
    //   addUpdateDialog(Context,Runnable): Unit
    //   showInstallCheckNextDialog(Z,Context): Unit
    //   showUpdateNextDialog(Z,Context): Unit
    // 前两个是入口，后两个是真正弹窗的下一层；四条都 before 跳过，返回 Unit（不是 null，
    // 因为 9.21 的返回类型是 kotlin.Unit，而不是 void）。开关每次调用现查，改完免重启。

    fun site21BlockUpdate(xp: IHookBridge, cl: ClassLoader) {
        val helper = "tv.danmaku.bili.update.utils.RuntimeHelper"
        val sig = "$helper#add{InstallCheck,Update}Dialog+show*NextDialog"
        val context = android.content.Context::class.java
        val targets: List<Pair<String, Array<Class<*>>>> = listOf(
            "addInstallCheckDialog" to arrayOf(context, Runnable::class.java),
            "addUpdateDialog" to arrayOf(context, Runnable::class.java),
            "showInstallCheckNextDialog" to arrayOf(java.lang.Boolean.TYPE, context),
            "showUpdateNextDialog" to arrayOf(java.lang.Boolean.TYPE, context),
        )
        var armed = 0
        val errors = mutableListOf<String>()
        for ((name, params) in targets) {
            val ok = runCatching {
                val cls = Class.forName(helper, false, cl)
                val m = cls.getDeclaredMethod(name, *params)
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 21, "$helper#$name"))
                    .intercept { chain ->
                        if (!Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UPDATE, false)) {
                            chain.proceed()
                        } else if (m.returnType == Void.TYPE) {
                            null
                        } else {
                            Unit // 9.21 的 Kotlin Unit 返回类型
                        }
                    }
                true
            }.getOrElse { false }
            if (ok) armed++ else errors += name
        }
        HookRegistry.register(
            F, 21, sig, resolved = armed > 0, armed = armed > 0,
            reason = if (armed == targets.size) {
                "update dialogs suppressed (all ${targets.size} entry points; switch read per call)"
            } else if (armed > 0) {
                "suppressed $armed/${targets.size}, missing=${errors.joinToString(",")}"
            } else {
                "RuntimeHelper update-dialog anchors not found"
            },
        )
    }

    private inline fun replace(
        xp: IHookBridge,
        feature: String,
        site: Int,
        sig: String,
        m: Method,
        crossinline value: () -> Any?,
    ) {
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(feature, site, sig))
            .intercept { value() } // 不调用 proceed：直接替换返回值
    }

    private inline fun filterList(source: List<*>, crossinline isAd: (Any?) -> Boolean): List<Any?>? =
        ProtoListFilter.filterList(source, isAd)

    private inline fun filterAfter(result: Any?, crossinline isAd: (Any?) -> Boolean): Any? {
        if (result !is List<*>) return result
        val filtered = filterList(result, isAd) ?: return result
        return filtered
    }

    private fun runIsLegacyAd(item: Any?, hasCm: Method): Boolean = runCatching {
        hasCm.invoke(item) == true
    }.getOrDefault(false)

    private fun isJsonAd(item: Any): Boolean = runCatching {
        item is Map<*, *> && AdFilter.isPegasusRawJsonAd(item)
    }.getOrDefault(false)

    private fun collapseAdView(view: View) {
        view.visibility = View.GONE
        val params = view.layoutParams ?: return
        params.height = 0
        if (params is ViewGroup.MarginLayoutParams) {
            params.topMargin = 0
            params.bottomMargin = 0
        }
        view.layoutParams = params
    }
}
