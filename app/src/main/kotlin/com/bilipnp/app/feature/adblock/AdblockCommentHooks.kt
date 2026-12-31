package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoListFilter
import java.lang.reflect.Method

/**
 * 去广告/净化 · 评论域（2026-12-31 第二轮：从 1216 行的 AdblockSites 按域拆出）。
 *
 * 成员：CommentSite / COMMENT_SITES / siteComments（proto 同步重载 + 9.24 KReplyMoss K 模型 +
 * 异步 MossResponseHandler 代理三套入口）+ site19CommentWordSearch（评论内「关键词搜索」行内链接）
 * + refilterProtoList 工具。锚点常量：REPLY_MOSS / REPLY_PKG。
 *
 * 由 [AdblockSites.install] 按原顺序调用（siteComments、site19 夹在 AdblockFeedHooks 的 site13 与 site18 之间）。
 */
internal object AdblockCommentHooks {

    private const val F = AdblockSplash.F

    private const val REPLY_MOSS = "com.bapis.bilibili.main.community.reply.v1.ReplyMoss"
    private const val REPLY_PKG = "com.bapis.bilibili.main.community.reply.v1."

    private data class CommentSite(
        val site: Int,
        val methodName: String,
        val reqType: String,
        val replyType: String,
        val alsoTop: Boolean,
    )

    private val COMMENT_SITES = listOf(
        CommentSite(14, "mainList", "${REPLY_PKG}MainListReq", "${REPLY_PKG}MainListReply", true),
        CommentSite(15, "dialogList", "${REPLY_PKG}DialogListReq", "${REPLY_PKG}DialogListReply", false),
        CommentSite(16, "previewList", "${REPLY_PKG}PreviewListReq", "${REPLY_PKG}PreviewListReply", false),
    )

    fun siteComments(xp: IHookBridge, cl: ClassLoader) {
        // 只保留 onlyAt / goods / feedback 三项评论过滤。
        val onlyAt = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_ONLYAT, false)
        val goods = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_GOODS, false)
        val commentFeedback = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_FEEDBACK, false)
        val configured = onlyAt || goods || commentFeedback

        if (!configured) {
            for (p in COMMENT_SITES) {
                HookRegistry.register(F, p.site, p.methodName, resolved = true, armed = false,
                    reason = "no filter configured")
            }
            HookRegistry.register(F, 17, "replyMoss-async", resolved = true, armed = false,
                reason = "(Req,MossResponseHandler) overloads unhooked; delivery path unverified (§5.1.3)")
            return
        }

        var asyncArmed = 0
        val ok = runCatching blk@{
            val moss = Class.forName(REPLY_MOSS, false, cl)
            val replyInfoCls = Class.forName("${REPLY_PKG}ReplyInfo", false, cl)
            val contentCls = Class.forName("${REPLY_PKG}Content", false, cl)
            val getContent = replyInfoCls.getDeclaredMethod("getContent")
            val getMessage = contentCls.getDeclaredMethod("getMessage")

            // goodsPrefetchedCache）与 appUrlSchema。宿主 7.4.0 上这些字段名未经 dex 证实，
            // 故**每一环都 runCatching**：拿不到就退化成「只按正文里的带货短链判定」，
            // 绝不因为反射失败而误杀（fail-open）。
            val urlsGetter = runCatching { contentCls.getDeclaredMethod("getUrlsMap") }.getOrNull()

            // ---- 第 1+2 层：反射适配 + 判定（ProtoCommentAdapter） ----
            val adapter = ProtoCommentAdapter(getContent, getMessage, urlsGetter, onlyAt, goods)
            val pred: (Any?) -> Boolean = { item -> adapter.hit(item) }
            for (p in COMMENT_SITES) {
                val req = Class.forName(p.reqType, false, cl)
                val replyCls = Class.forName(p.replyType, false, cl)
                // ★ 2026-11-26 9.20：Moss 同步重载统一改名 `xxx` → `executeXxx`
                //   （和 playView → executePlayView 同源）；旧名只剩 (Req,Handler)V 异步重载。
                //   先找 executeXxx，再回退旧名（旧宿主仍用原名）。
                val execName = "execute" + p.methodName.replaceFirstChar { it.uppercaseChar() }
                val m = runCatching { moss.getDeclaredMethod(execName, req) }
                    .getOrElse { moss.getDeclaredMethod(p.methodName, req) }
                val getReplies = replyCls.getDeclaredMethod("getRepliesList")
                val sig = "${p.methodName}(${p.reqType.substringAfterLast('.')})->${p.replyType.substringAfterLast('.')}"
                val diag = java.util.concurrent.atomic.AtomicInteger(0)
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, p.site, sig))
                    .intercept { chain ->
                        if (diag.get() < 3) Logger.d("ui", "replySync enter site=" + p.site)
                        val r = chain.proceed() ?: return@intercept null
                        val before = runCatching { (getReplies.invoke(r) as? List<*>)?.size ?: -1 }
                            .getOrDefault(-1)
                        var msg: Any = refilterProtoList(r, getReplies, "clearReplies", "addAllReplies", pred) ?: r
                        if (p.alsoTop) {
                            val getTop = runCatching { msg.javaClass.getDeclaredMethod("getTopRepliesList") }.getOrNull()
                            if (getTop != null) {
                                msg = refilterProtoList(msg, getTop, "clearTopReplies", "addAllTopReplies", pred) ?: msg
                            }
                        }
                        if (commentFeedback && p.alsoTop) adapter.clearFeedbackQoe(msg)
                        if (diag.getAndIncrement() < 6) {
                            val after = runCatching { (getReplies.invoke(msg) as? List<*>)?.size ?: -1 }
                                .getOrDefault(-1)
                            val atCount = runCatching {
                                (getReplies.invoke(msg) as? List<*>)?.count { item ->
                                    val t = runCatching {
                                        getMessage.invoke(getContent.invoke(item)) as? String
                                    }.getOrNull()
                                    t != null && t.trimStart().startsWith("@")
                                } ?: 0
                            }.getOrDefault(0)
                            Logger.d("ui", "comment site=" + p.site + " before=" + before + " after=" + after +
                                    " atLeft=" + atCount + " onlyAt=" + onlyAt,
                            )
                        }
                        msg
                    }
                HookRegistry.register(F, p.site, sig, resolved = true, armed = true,
                    reason = "comment list filtered (onlyAt=$onlyAt" +
                        (if (goods) ", goods=true(urlsMap=${urlsGetter != null})" else "") +
                        (if (commentFeedback) ", comment_feedback=true" else "") + ")")
            }
            // ---- site 17：三个 (Req, MossResponseHandler) 异步重载（handler 代理过滤） --------
            // 诊断（9.24）：确认评论列表到底走哪条入口。KReplyMoss.mainList 是协程包装，
            // 若宿主改走它，sync/async 两条钩子都看不到 —— 先打点再决定落点。
            runCatching {
                val k = Class.forName("${REPLY_PKG}KReplyMoss", false, cl)
                for (km in k.declaredMethods.filter {
                    it.name in setOf("mainList", "dialogList", "previewList") &&
                        it.parameterCount in setOf(2, 5)
                }) {
                    val label = "kmoss.${km.name}/${km.parameterCount}"
                    runCatching {
                        xp.hook(km).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 17, label))
                            .intercept { chain ->
                                Logger.d("ui", "KReplyMoss hit " + label)
                                chain.proceed()
                            }
                    }.onFailure { Logger.d("adblock", "$label hook failed: ${it.javaClass.simpleName}") }
                }
            }.onFailure { Logger.d("adblock", "KReplyMoss probe: ${it.javaClass.simpleName}") }
            // ---- 9.24：评论列表改走 KReplyMoss（kotlinx 协程封装，内部用 kf01 回调） ----
            // 真机探针：`KReplyMoss hit kmoss.mainList/2|/5`，而 proto 的 executeMainList /
            // mainList(Req,Handler) 一次都没进 —— 所以旧的两条链在 9.24 全是死钩子。
            // 这里在 K 模型的回调边界过滤：KMainListReply.getReplies()/getTopReplies() 是可变 List，
            // 直接原地删除命中项，不动其它字段（不重建 29 参数的 data class）。
            // ---- 第 3 层：KReplyMoss K 模型（9.24+）过滤钩子 ----
            val kArmed = installKReplyModelHooks(xp, cl, onlyAt, goods)
            // ---- 第 3 层：异步 MossResponseHandler 代理 ----
            asyncArmed = installAsyncHandlerProxies(xp, cl, moss, pred)
            true
        }.getOrElse { false }

        if (!ok) {
            for (p in COMMENT_SITES) {
                HookRegistry.register(F, p.site, p.methodName, resolved = true, armed = false,
                    reason = "reply anchor not found")
            }
        }
        HookRegistry.register(F, 17, "replyMoss-async", resolved = true, armed = asyncArmed > 0,
            reason = if (asyncArmed > 0) "async reply handler proxied on $asyncArmed/3 overload(s)"
            else "(Req,MossResponseHandler) overloads unhooked; delivery path unverified (§5.1.3)")
    }

    fun site19CommentWordSearch(xp: IHookBridge, cl: ClassLoader) {
        val sig = "reply.v1.Content#internalGetUrls"
        if (!Prefs.bool(Prefs.K_ADBLOCK_WORD_SEARCH, false)) {
            HookRegistry.register(F, 19, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val content = Class.forName("${REPLY_PKG}Content", false, cl)
            val m = content.getDeclaredMethod("internalGetUrls")
            val id = HookRegistry.makeId(F, 19, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val map = r as? MutableMap<Any?, Any?> ?: return@intercept r
                        val drop = map.entries.mapNotNull { e ->
                            if ((e.value as? String)?.startsWith("bilibili://search?from=appcommentline_search") == true)
                                e.key else null
                        }
                        drop.forEach { runCatching { map.remove(it) } }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 19, sig, resolved = true, armed = ok,
            reason = if (ok) "comment inline search links stripped" else "Content.internalGetUrls not found")
    }

    /**
     * protobuf-lite 消息的列表字段过滤（评论链路专用）：
     * `msg.listGetter()` 过滤后如有变化，经
     * `msg.toBuilder().clearX().addAllX(filtered).build()` 重建（lite 契约）。
     * 任何一步失败返回 null =「无需替换 / 回退原结果」，绝不动宿主原集合。
     */
    private inline fun refilterProtoList(
        msg: Any,
        listGetter: Method,
        clearName: String,
        addAllName: String,
        crossinline isAd: (Any?) -> Boolean,
    ): Any? = ProtoListFilter.refilterProtoList(msg, listGetter, clearName, addAllName, isAd)

    /**
     * 评论域 · 第 1+2 层：proto 评论的**反射适配** + **判定**（2026-12-31 拆分自 siteComments 的局部函数）。
     *
     * 反射取宿主 proto 对象的正文 / 商品链接字段（每一环 runCatching，拿不到就退化，fail-open），
     * 并按 onlyAt / goods 两个开关回答「这条要不要过滤」。无状态：只持有反射句柄与两个开关。
     */
    private class ProtoCommentAdapter(
        private val getContent: Method,
        private val getMessage: Method,
        private val urlsGetter: Method?,
        private val onlyAt: Boolean,
        private val goods: Boolean,
    ) {
        fun probeOf(url: Any?): CommentFilter.UrlProbe {
            if (url == null) return CommentFilter.UrlProbe(null, false, 0L, 0L, true)
            val cls = url.javaClass
            val schema = runCatching { cls.getMethod("getAppUrlSchema").invoke(url) as? String }.getOrNull()
            val hasExtra = runCatching { cls.getMethod("hasExtra").invoke(url) as? Boolean }.getOrNull() ?: false
            val extra = if (hasExtra) runCatching { cls.getMethod("getExtra").invoke(url) }.getOrNull() else null

            fun longOf(name: String): Long =
                if (extra == null) 0L
                else runCatching { (extra.javaClass.getMethod(name).invoke(extra) as? Number)?.toLong() }
                    .getOrNull() ?: 0L

            val cacheEmpty = if (extra == null) true else
                runCatching { (extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String)?.isEmpty() }
                    .getOrNull() ?: true

            return CommentFilter.UrlProbe(
                appUrlSchema = schema,
                hasExtra = hasExtra,
                goodsCmControl = longOf("getGoodsCmControl"),
                goodsItemId = longOf("getGoodsItemId"),
                goodsPrefetchedCacheEmpty = cacheEmpty,
            )
        }

        fun goodsProbes(item: Any?): List<CommentFilter.UrlProbe> {
            val getter = urlsGetter ?: return emptyList()
            val map = runCatching { getter.invoke(getContent.invoke(item)) as? Map<*, *> }
                .getOrNull() ?: return emptyList()
            return runCatching { map.values.map { probeOf(it) } }.getOrDefault(emptyList())
        }

        fun clearFeedbackQoe(reply: Any?) {
            if (reply == null) return
            runCatching {
                val qoe = reply.javaClass.getMethod("getQoe").invoke(reply) ?: return
                val v = runCatching { (qoe.javaClass.getMethod("getTypeValue").invoke(qoe) as? Number)?.toInt() }
                    .getOrNull()
                    ?: runCatching { (qoe.javaClass.getMethod("getType").invoke(qoe) as? Enum<*>)?.ordinal }
                        .getOrNull() ?: -1
                if (!CommentFilter.isFeedbackQoe(v)) return
                reply.javaClass.getMethod("clearQoe").invoke(reply)
            }
        }

        /** 判定：这条 proto 评论要不要过滤掉（只按 @ / 带货两个开关，取不到字段一律 false）。 */
        fun hit(item: Any?): Boolean = runCatching {
            val text = getMessage.invoke(getContent.invoke(item)) as? String
            if (onlyAt && CommentFilter.isOnlyAtMessage(text)) return@runCatching true
            if (goods && CommentFilter.isGoodsComment(text, goodsProbes(item))) return@runCatching true
            false
        }.getOrDefault(false)
    }

    /**
     * 评论域 · 第 3 层（K 模型）：9.24+ 评论走 KReplyMoss（kotlinx 协程封装）。
     *
     * 三处过滤点：K 模型 getter（getReplies / getTopReplies）、单条置顶 getter（getUpTop / getAdminTop /
     * getVoteTop）、协程内部匿名回调 onNext。只按 onlyAt / goods 两个开关；kdiag 只输出长度/布尔/非敏感前缀。
     *
     * @return 成功装上的钩子数（0 = K 模型锚点不在，老链路不受影响）
     */
    private fun installKReplyModelHooks(
        xp: IHookBridge,
        cl: ClassLoader,
        onlyAt: Boolean,
        goods: Boolean,
    ): Int {
        var kArmed = 0
        val kGetProbe = java.util.concurrent.atomic.AtomicInteger(0)
        val kCbProbe = java.util.concurrent.atomic.AtomicInteger(0)
        val kDiagProbe = java.util.concurrent.atomic.AtomicInteger(0)
        runCatching {
            fun textOfK(item: Any?): String? = runCatching {
                val content = item!!.javaClass.getMethod("getContent").invoke(item)
                content?.javaClass?.getMethod("getMessage")?.invoke(content) as? String
            }.getOrNull()

            // ---- 2026-12-27：K 模型（9.24+）带货评论判定 ----------------------------
            // 旧实现这里只做了 onlyAt，注释写「K 模型的带货字段与 proto 不同」—— 实测 9.25
            // dexdump（classes39.dex）KReplyInfo.getContent() -> KContent：
            //   - getCardInfo() -> KGoodsCardInfo?（评论挂的商品卡，没挂卡时为 null）
            //   - getUrls() -> Map<String, KUrl>；KUrl.getAppUrlSchema() 同 proto；
            //     KUrl.getExtra() -> KUrl$KExtra?（可空），字段 goodsItemId(1) /
            //     goodsPrefetchedCache(2) / goodsShowType(3) / goodsCmControl(5) 与 proto 同构。
            // 所以 K 模型可以直接复用 CommentFilter.isGoodsComment，再补上 proto 没有处理的 cardInfo。
            fun probeOfK(url: Any?): CommentFilter.UrlProbe {
                if (url == null) return CommentFilter.UrlProbe(null, false, 0L, 0L, true)
                val cls = url.javaClass
                val schema = runCatching { cls.getMethod("getAppUrlSchema").invoke(url) as? String }.getOrNull()
                val extra = runCatching { cls.getMethod("getExtra").invoke(url) }.getOrNull()
                fun longOf(name: String): Long =
                    if (extra == null) 0L
                    else runCatching { (extra.javaClass.getMethod(name).invoke(extra) as? Number)?.toLong() }
                        .getOrNull() ?: 0L
                val cacheEmpty = if (extra == null) true else
                    runCatching { (extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String)?.isEmpty() }
                        .getOrNull() ?: true
                return CommentFilter.UrlProbe(
                    appUrlSchema = schema,
                    hasExtra = extra != null,
                    goodsCmControl = longOf("getGoodsCmControl"),
                    goodsItemId = longOf("getGoodsItemId"),
                    goodsPrefetchedCacheEmpty = cacheEmpty,
                )
            }

            fun goodsK(item: Any?): Boolean {
                if (item == null) return false
                val content = runCatching {
                    item.javaClass.getMethod("getContent").invoke(item)
                }.getOrNull() ?: return false
                val text = runCatching {
                    content.javaClass.getMethod("getMessage").invoke(content) as? String
                }.getOrNull()
                // 商品卡：cardInfo 非空且带任一有效字段（name/jumpLink/schemaUrl/cardType）才算，
                // 避免把服务端下发的空壳 KGoodsCardInfo() 误判成带货。
                val card = runCatching {
                    content.javaClass.getMethod("getCardInfo").invoke(content)
                }.getOrNull()
                if (card != null) {
                    val meaningful = runCatching {
                        val name = card.javaClass.getMethod("getName").invoke(card) as? String
                        val jump = card.javaClass.getMethod("getJumpLink").invoke(card) as? String
                        val schema = card.javaClass.getMethod("getSchemaUrl").invoke(card) as? String
                        val type = (card.javaClass.getMethod("getCardType").invoke(card) as? Number)?.toInt() ?: 0
                        !name.isNullOrEmpty() || !jump.isNullOrEmpty() || !schema.isNullOrEmpty() || type != 0
                    }.getOrDefault(false)
                    if (meaningful) return true
                }
                val urls = runCatching {
                    content.javaClass.getMethod("getUrls").invoke(content) as? Map<*, *>
                }.getOrNull()
                val probes = urls?.values?.mapNotNull { u -> runCatching { probeOfK(u) }.getOrNull() }
                    ?: emptyList()
                return CommentFilter.isGoodsComment(text, probes)
            }

            // 诊断：前 24 条打印 K 模型字段摘要（正文长度 / 商品卡 / 链接 / extra），
            // 只输出长度、布尔与非敏感前缀，避免评论正文与长 id 落明文日志。
            fun kdiag(item: Any?, where: String) {
                if (kDiagProbe.getAndIncrement() >= 24) return
                runCatching {
                    val content = item!!.javaClass.getMethod("getContent").invoke(item) ?: return@runCatching
                    val text = content.javaClass.getMethod("getMessage").invoke(content) as? String
                    val card = content.javaClass.getMethod("getCardInfo").invoke(content)
                    val cardDesc = if (card == null) "none" else {
                        val name = runCatching { card.javaClass.getMethod("getName").invoke(card) as? String }.getOrNull()
                        val type = runCatching { (card.javaClass.getMethod("getCardType").invoke(card) as? Number)?.toInt() }.getOrNull()
                        val jump = runCatching { card.javaClass.getMethod("getJumpLink").invoke(card) as? String }.getOrNull()
                        "type=" + type + ",nameLen=" + (name?.length ?: -1) + ",jumpLen=" + (jump?.length ?: -1)
                    }
                    val urls = runCatching { content.javaClass.getMethod("getUrls").invoke(content) as? Map<*, *> }.getOrNull()
                    val sb = StringBuilder()
                    sb.append("Kdiag ").append(where)
                        .append(" textLen=").append(text?.length ?: -1)
                        .append(" card=").append(cardDesc)
                        .append(" links=").append(urls?.size ?: -1)
                    urls?.values?.forEachIndexed { i, u ->
                        if (i >= 4) return@forEachIndexed
                        val schema = runCatching { u?.javaClass?.getMethod("getAppUrlSchema")?.invoke(u) as? String }.getOrNull() ?: ""
                        val extra = runCatching { u?.javaClass?.getMethod("getExtra")?.invoke(u) }.getOrNull()
                        sb.append(" L").append(i).append("[schema=").append(schema.substringBefore('?').take(48)).append(" extra=")
                        if (extra == null) sb.append("none")
                        else {
                            val cm = runCatching { (extra.javaClass.getMethod("getGoodsCmControl").invoke(extra) as? Number)?.toLong() }.getOrNull() ?: 0L
                            val itemId = runCatching { (extra.javaClass.getMethod("getGoodsItemId").invoke(extra) as? Number)?.toLong() }.getOrNull() ?: 0L
                            val cache = runCatching { extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String }.getOrNull()
                            sb.append("cm=").append(cm)
                                .append(",itemNz=").append(itemId != 0L)
                                .append(",cacheLen=").append(cache?.length ?: -1)
                        }
                        sb.append("]")
                    }
                    Logger.d("ui", sb.toString())
                }
            }

            fun hitK(item: Any?): Boolean {
                val text = textOfK(item)
                if (onlyAt && CommentFilter.isOnlyAtMessage(text)) return true
                return goods && runCatching { goodsK(item) }.getOrDefault(false)
            }

            fun filterK(reply: Any?): Int {
                if (reply == null) return 0
                var dropped = 0
                for (getter in listOf("getReplies", "getTopReplies")) {
                    val list = runCatching {
                        reply.javaClass.getMethod(getter).invoke(reply) as? MutableList<Any?>
                    }.getOrNull() ?: continue
                    if (list.isEmpty()) continue
                    val before = list.size
                    val it = list.iterator()
                    while (it.hasNext()) {
                        val item = it.next()
                        val hit = (onlyAt && CommentFilter.isOnlyAtMessage(textOfK(item))) ||
                            (goods && runCatching { goodsK(item) }.getOrDefault(false))
                        if (hit) {
                            it.remove()
                            dropped++
                        }
                    }
                    if (dropped > 0) {
                        Logger.d("ui", "Kfilter $getter before=$before after=${list.size}",)
                    }
                }
                return dropped
            }

            // ★ 兜底铁律：不管走 /2 直连回调还是 /5 协程回调，UI 最终都要调
            //   `KMainListReply#getReplies()` / `getTopReplies()` 取列表 —— 在这两个 getter 上
            //   返回**过滤后的新列表**，覆盖所有入口（含缓存重放），且不改宿主对象。
            for (replyName in listOf("KMainListReply", "KDialogListReply", "KPreviewListReply")) {
                val rc = runCatching { Class.forName(REPLY_PKG + replyName, false, cl) }.getOrNull() ?: continue
                for (getter in listOf("getReplies", "getTopReplies")) {
                    val gm = runCatching { rc.getDeclaredMethod(getter) }.getOrNull() ?: continue
                    runCatching {
                        gm.isAccessible = true
                        xp.hook(gm).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 17, "kget.$replyName.$getter"))
                            .intercept { chain ->
                                val original = chain.proceed() as? List<*> ?: return@intercept chain.proceed()
                                if (kGetProbe.getAndIncrement() < 3) {
                                    Logger.d("ui", "Kgetter call $replyName.$getter size=${original.size} onlyAt=$onlyAt goods=$goods",
                                    )
                                }
                                if (original.isEmpty()) return@intercept original
                                // 诊断：前 24 条打印 K 模型字段摘要（不受开关门控，开关关闭时也能看出字段形态）
                                original.forEachIndexed { idx, item ->
                                    runCatching { kdiag(item, "$replyName.$getter#$idx") }
                                }
                                if (!onlyAt && !goods) return@intercept original
                                val kept = ArrayList<Any?>(original.size)
                                var dropped = 0
                                for (item in original) {
                                    if (hitK(item)) dropped++ else kept.add(item)
                                }
                                if (dropped == 0) original else {
                                    Logger.d("ui", "Kgetter $replyName.$getter before=${original.size} after=${kept.size}",
                                    )
                                    kept
                                }
                            }
                        kArmed++
                    }.onFailure { Logger.d("adblock", "kgetter $replyName.$getter: ${it.javaClass.simpleName}") }
                }
                // 单条置顶：KMainListReply / KPreviewListReply 的 getUpTop（UP主置顶）/
                // getAdminTop（管理员置顶）/ getVoteTop（投票置顶）返回 KReplyInfo?，命中时返回 null。
                for (getter in listOf("getUpTop", "getAdminTop", "getVoteTop")) {
                    val gm = runCatching { rc.getDeclaredMethod(getter) }.getOrNull() ?: continue
                    runCatching {
                        gm.isAccessible = true
                        xp.hook(gm).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 17, "ktop.$replyName.$getter"))
                            .intercept { chain ->
                                val original = chain.proceed()
                                if (original == null) return@intercept null
                                runCatching { kdiag(original, "$replyName.$getter") }
                                if ((!onlyAt && !goods) || !hitK(original)) return@intercept original
                                Logger.d("ui", "Ktop dropped $replyName.$getter",)
                                null
                            }
                        kArmed++
                    }.onFailure { Logger.d("adblock", "ktop $replyName.$getter: ${it.javaClass.simpleName}") }
                }
            }

            // 协程封装把回包交给这些内部匿名回调（`KReplyMoss$<method>$$inlined$suspendCall$N`），
            // 它们的 `onNext(Object)` 就是唯一能同时看到「回包 + 后续消费」的位置。
            for (method in listOf("mainList", "dialogList", "previewList")) {
                val d = '$'
                val variants = listOf(
                    d + "inlined" + d + "suspendCall" + d + "1",
                    d + "inlined" + d + "suspendCall" + d + "default" + d + "1",
                )
                for (variant in variants) {
                    val name = REPLY_PKG + "KReplyMoss" + d + method + d + variant
                    val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
                    val m = cls.declaredMethods.firstOrNull {
                        it.name == "onNext" && it.parameterCount == 1
                    } ?: continue
                    runCatching {
                        m.isAccessible = true
                        xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 17, "kmoss.onNext.$method"))
                            .intercept { chain ->
                                if (kCbProbe.getAndIncrement() < 6) {
                                    Logger.d("ui", "Kcallback $method payload=" +
                                            (chain.getArg(0)?.javaClass?.simpleName ?: "null"),
                                    )
                                }
                                runCatching { filterK(chain.getArg(0)) }
                                chain.proceed()
                            }
                        kArmed++
                    }.onFailure { Logger.d("adblock", "kmoss.$method onNext hook failed: ${it.javaClass.simpleName}") }
                }
            }
        }.onFailure { Logger.d("adblock", "KReplyMoss filter install: ${it.javaClass.simpleName}") }
        if (kArmed > 0) {
            HookRegistry.register(
                F, 17, "kReplyMoss-filter", resolved = true, armed = true,
                reason = "K-model reply filter on $kArmed entry(s); onlyAt=$onlyAt goods=$goods",
            )
            Logger.i("adblock", "kReplyMoss filter armed=$kArmed")
        }
        return kArmed
    }

    /**
     * 评论域 · 第 3 层（异步 handler）：9.20 的同步入口改名 executeXxx 之后，宿主实际可能走异步重载
     * （MossResponseHandler 流式回调）。按 [COMMENT_SITES] 逐个代理 handler：onNext / onNextForAck
     * 的载荷先过同一套 pred 再转发。
     *
     * @return 代理成功的重载数
     */
    private fun installAsyncHandlerProxies(
        xp: IHookBridge,
        cl: ClassLoader,
        moss: Class<*>,
        pred: (Any?) -> Boolean,
    ): Int {
        var armed = 0
        runCatching {
            val handlerCls = Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, cl)
            for (p in COMMENT_SITES) {
                val req = Class.forName(p.reqType, false, cl)
                val replyCls = Class.forName(p.replyType, false, cl)
                val getReplies = replyCls.getDeclaredMethod("getRepliesList")
                val m = runCatching { moss.getDeclaredMethod(p.methodName, req, handlerCls) }.getOrNull()
                    ?: continue
                val sig = "replyMoss-async.${p.methodName}"
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 17, sig))
                    .intercept { chain ->
                        val delegate = chain.args.getOrNull(1)
                        val proxy = runCatching {
                            if (delegate == null) null else java.lang.reflect.Proxy.newProxyInstance(
                                handlerCls.classLoader ?: AdblockFeature::class.java.classLoader,
                                arrayOf(handlerCls),
                            ) { _, method, args ->
                                when (method.name) {
                                    "onNext", "onNextForAck" -> {
                                        val payload = args?.firstOrNull()
                                        val filtered = if (payload != null) {
                                            refilterProtoList(payload, getReplies, "clearReplies", "addAllReplies", pred)
                                                ?: payload
                                        } else payload
                                        runCatching { method.invoke(delegate, filtered) }.getOrNull()
                                    }
                                    else -> runCatching { method.invoke(delegate, *(args ?: emptyArray())) }.getOrNull()
                                }
                            }
                        }.getOrNull()
                        if (proxy == null) chain.proceed() else chain.proceed(arrayOf(chain.args.getOrNull(0), proxy))
                    }
                armed++
            }
        }
        return armed
    }
}
