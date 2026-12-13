package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **搜索页数据面**（2026-12-13 从 `SponsorFeature` 拆出，第四刀）。
 *
 * 空间页能靠「卡片根 View 的 tag 挂着卡数据对象」拿到 bvid，但**搜索页没有这回事**：
 * 真机探针 `SEARCH TAG OBJ #0 none (no card-data tag)` + `CARD TAGS #0:` 空 ——
 * 搜索结果的卡片 View 上一个 tag 都没有。
 *
 * ⇒ 只能从数据面拿「标题 → bvid」，视图侧再按标题反查（与首页/关注同一条路）。
 *
 * 锚点（dexsql 实证，`polymer/app/search/v1/` 共 453 个类）：
 * `SearchMoss#searchAll/searchByType` 的同步（1 参）与异步（2 参，带 `MossResponseHandler`）两个重载。
 *
 * bvid 从哪来（AvItem/Item 里**没有** bvid 字段）：
 * ```
 * AvItem: cover_ ctime_ danmaku_ duration_ goto_ param_ play_ position_ title_ uri_
 * Item  : cardItem_ goto_ linktype_ param_ position_ trackid_ uri_
 * ```
 * ⇒ 从 `uri_`（`bilibili://video/<aid>`）或 `param_`（纯数字 aid）取 aid，再用 [BvConverter] 本地换算，
 * 不发任何请求。这条链路**只读旁听**，任何一环失败都只是「搜索页没有角标」。
 *
 * 拆分边界：不读播放心跳状态；`SEARCH_DIAG` / `FORCE_LABEL_*` / `searchHolderProbe` 仍留在
 * `SponsorFeature`（扫描侧在用），本对象不引用它们。
 */
internal object SponsorSearchLabels {

    internal fun installSearchLabelData(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(SEARCH_MOSS, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.i("sponsor", "search label data: $SEARCH_MOSS not found")
            return false
        }
        var armed = 0
        for (name in SEARCH_METHODS) {
            // ① 同步重载：返回值照原样传下去，只是旁听
            val sync = runCatching {
                cls.methods.firstOrNull { it.name == name && it.parameterTypes.size == 1 }
            }.getOrNull()
            if (sync != null) {
                val ok = runCatching {
                    xp.hook(sync)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 30,
                                "sponsor.thumb_label(search.$name sync)",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { takeSearchReply(r) }
                            r
                        }
                    true
                }.getOrDefault(false)
                if (ok) armed++
                Logger.i("sponsor", "search label data $name(sync) armed=$ok")
            }
            // ② 异步重载：代理 handler，`onNext` 里偷看一眼
            val async = runCatching {
                cls.methods.firstOrNull { it.name == name && it.parameterTypes.size == 2 }
            }.getOrNull()
            if (async != null) {
                val ok = runCatching {
                    xp.hook(async)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 31,
                                "sponsor.thumb_label(search.$name async)",
                            ),
                        )
                        .intercept { chain ->
                            val delegate = chain.args.getOrNull(1)
                            val proxy = if (delegate == null) {
                                null
                            } else {
                                runCatching {
                                    SponsorFeature.wrapMossHandler(delegate) { reply -> takeSearchReply(reply) }
                                }.getOrNull()
                            }
                            if (proxy == null) {
                                chain.proceed()
                            } else {
                                chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
                            }
                        }
                    true
                }.getOrDefault(false)
                if (ok) armed++
                Logger.i("sponsor", "search label data $name(async) armed=$ok")
            }
        }
        return armed > 0
    }

    /** 搜索 Moss 的类名与两个方法名（`searchAll` 综合 / `searchByType` 分区）。 */
    private const val SEARCH_MOSS = "com.bapis.bilibili.polymer.app.search.v1.SearchMoss"

    /**
     * 搜索页诊断日志总闸（2026-11-04）。
     *
     * 探针（`search scan` / `search miss` / `CARD TAGS` / `SEARCH TAG OBJ`）在定位
     * 「搜索卡为什么解析不出 bvid」时是必需的，但它们都要遍历卡片子树 ——
     * 平时留着就是白烧主线程。默认**关**，要排查时改成 true 重新装包即可。
     */
    private const val SEARCH_DIAG = false

    /**
     * **验收用**：不管服务端有没有标注，每张卡都画一个 `sponsor` 角标。
     *
     * 只用于「各页面能不能正常贴标」的逐页验收（默认 **false**，发布前必须是 false）。
     * 打开时角标位置/性能/复用逻辑与真实路径完全一致，只是分类恒为 [FORCE_LABEL_CATEGORY]。
     */
    private const val FORCE_LABEL_ALL = false

    private const val FORCE_LABEL_CATEGORY = "sponsor"
    private val SEARCH_METHODS = arrayOf("searchAll", "searchByType")

    /** 搜索页 holder 探针计数（一次性）。 */
    @Volatile
    private var searchHolderProbe = 0

    /** `bilibili://video/<aid>` 里的 aid（正则提为常量，不在热路径里编译）。 */
    private val VIDEO_URI_AID = Regex("""bilibili://video/(\d{3,})""")

    /** 搜索数据面诊断计数。 */
    @Volatile
    private var searchFeedProbe = 0

    /** 搜索数据面里成功登记的 (标题, bvid) 条数（诊断）。 */
    @Volatile
    private var searchFeedHits = 0

    /**
     * 解析一条 `Item`：取标题 + 从 `uri`/`param` 推 bvid，写进「标题 → bvid」累积缓存。
     *
     * 只处理 `goto == av` 的卡（用户卡/番剧卡/直播卡没有 bvid，跳过即可）。
     */
    internal fun takeSearchReply(reply: Any?) {
        reply ?: return
        // ★ 2026-11-04 诊断：先证「钩子到底有没有触发」——
        //   之前只解析不报，日志里空白时无法区分「钩子没挂上」和「解析失败」。
        if (searchReplyProbe < 3) {
            searchReplyProbe++
            val n = runCatching {
                (CompatReflect.callMethod(reply, "getItemList") as? List<*>)?.size
            }.getOrNull()
            Logger.i("sponsor", "search reply cls=${reply.javaClass.simpleName} items=$n")
        }
        val items = runCatching {
            CompatReflect.callMethod(reply, "getItemList") as? List<*>
        }.getOrNull() ?: return
        if (items.isEmpty()) return
        takeSearchList(items)
    }

    /** 数据面解析通过次数（诊断）。 */
    @Volatile
    private var searchReplyProbe = 0

    /**
     * 解析一批搜索条目：取标题 + 从 `uri`/`param` 推 bvid，写进「标题 → bvid」累积缓存。
     *
     * ★ 2026-11-04：`Item` 上**没有 `getCardItem()`**（dexsql 查 `class_methods` 实证：
     * `Item` 只有 `getGoto/getLinktype/getParam/getUri`，oneof 的访问器不是这个名字）——
     * 所以标题从 `Item` 本身取不到时，退回 `getCardItemCase()` 拿不到就跳过，
     * 只要能拿到 `uri`/`param`，bvid 照样能推出来（标题留给视图侧自己读）。
     */
    private fun takeSearchList(items: List<*>) {
        var added = 0
        var titled = 0
        val dump = StringBuilder()
        for (raw in items) {
            val item = raw ?: continue
            // ★★★ 2026-11-04 关键修正（真机 `search feed n=20 ... [t=你要买<em class=" ...]`）：
            //   搜索接口的 `AvItem.title` **带高亮标签**（B 站把命中的关键词包在
            //   `<em class="keyword">…</em>` 里），而卡片上是纯文本 ⇒ 原标题直接进
            //   「标题 → bvid」缓存后**永远匹配不上**，搜索页一条标签都出不来。
            //   ⇒ 先剥标签再登记。
            val title = cleanSearchTitle(searchTitleOf(item))
            val uri = runCatching {
                CompatReflect.callMethod(item, "getUri") as? String
            }.getOrNull()
            val param = runCatching {
                CompatReflect.callMethod(item, "getParam") as? String
            }.getOrNull()
            val bvid = bvidFromSearchItem(uri, param)
            if (searchFeedProbe < 5 && dump.length < 200) {
                // ★ 只打标题：`uri`/`param` 里有 `bilibili://video/…`，会被日志脱敏器
                //   整行 redact（先把诊断信息毁掉），所以不打了。
                dump.append("[t=${title?.take(14) ?: "-"} bv=${bvid?.take(12) ?: "-"}] ")
            }
            if (!title.isNullOrBlank()) titled++
            if (!title.isNullOrBlank() && !bvid.isNullOrEmpty()) {
                HomeFeedLabels.rememberTitle(title, bvid)
                added++
            }
        }
        if (searchFeedProbe < 5) {
            searchFeedProbe++
            Logger.i("sponsor", "search feed n=${items.size} titled=$titled added=$added $dump")
        }
        if (added > 0) {
            searchFeedHits += added
            Logger.d("sponsor", "search feed total=$searchFeedHits")
            runCatching { SponsorFeature.scheduleRescan() }
        }
    }

    /** 搜索标题里的高亮标签正则（`<em class="keyword">` 等）。 */
    private val SEARCH_TITLE_TAG = Regex("""<[^>]{1,80}>""")

    /**
     * 剥掉搜索接口标题里的 HTML 高亮标签与实体。
     *
     * 真机实证：`AvItem.getTitle()` 返回的是 `你要买<em class="keyword">x300</em>…`，
     * 而卡片 `TextView` 上是纯文本。不剥 ⇒ 标题索引永远匹配不上（搜索页标签全灭）。
     */
    private fun cleanSearchTitle(raw: String?): String? {
        val s = raw?.takeIf { it.isNotBlank() } ?: return null
        var t = SEARCH_TITLE_TAG.replace(s, "")
        t = t.replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
        return t.trim().ifEmpty { null }
    }

    /**
     * 搜索条目里的标题。
     *
     * `Item` 的 oneof 卡是内层对象（`AvItem` 等），7.4.0 上**没有** `getCardItem()`；
     * 这里按「先试 `getCardItem`，再试 `getCardItemCase` 后逐字段找带 title 的卡」的顺序降级，
     * 全拿不到就返回 null（视图侧仍可按 `uri/param` 推出来的 bvid 反查，不依赖标题）。
     */
    private fun searchTitleOf(item: Any): String? {
        runCatching {
            CompatReflect.callMethod(item, "getCardItem")?.let { card ->
                (CompatReflect.callMethod(card, "getTitle") as? String)?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
        }
        // 降级：逐个非基本类型字段找「带 getTitle 的那个卡对象」
        for (f in item.javaClass.declaredFields) {
            if (f.type.isPrimitive || f.type == String::class.java) continue
            val v = runCatching { f.isAccessible = true; f.get(item) }.getOrNull() ?: continue
            val t = runCatching { CompatReflect.callMethod(v, "getTitle") as? String }.getOrNull()
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    /**
     * 从搜索条的 `uri` / `param` 推 bvid。
     *
     * 顺序：先找 `BV…` 字面量（新版本服务端可能已经给 bvid），
     * 再解析 `bilibili://video/<aid>`，最后把纯数字的 `param` 当 aid。
     */
    private fun bvidFromSearchItem(uri: String?, param: String?): String? {
        SponsorUtil.BVID_IN_VIEW.find(uri.orEmpty())?.let { return it.value }
        SponsorUtil.BVID_IN_VIEW.find(param.orEmpty())?.let { return it.value }
        val aid = VIDEO_URI_AID.find(uri.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
            ?: param?.trim()?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }?.toLongOrNull()
        if (aid == null || aid <= 0L) return null
        return runCatching { BvConverter.toBvid(aid) }.getOrNull()
    }
}

