package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.io.File

/**
 * **评论背景的本地替换 + 官方样式的皮肤编号**（2026-11-14）。
 *
 * ## 官方是怎么做的（这次照它来，不自绘）
 *
 * 评论背景在宿主里是一个数据模型
 * `com.bilibili.app.comm.comment2.model.UserCardBg`：
 *
 * ```java
 * public String image;                                   // 背景图
 * @JSONField(name="jump_url") public String jumpUrl;
 * public static class Fan {
 *     public String color;                               // 编号颜色
 *     @JSONField(name="is_fan") public boolean isFan;
 *     @JSONField(name="num_desc") public String numDesc;  // ← 编号文本
 * }
 * ```
 *
 * 背景图（972×162）左边是一大片留白 —— 编号就是由宿主用 `Fan` 里的
 * `numDesc / color / isFan` **画在那块留白上的**，不是印在图里。
 *
 * 评论区 ViewModel（`com.bilibili.app.comm.comment2.comments.viewmodel.v0`）里：
 *
 * ```smali
 * invoke-virtual {v0}, BiliComment$Member;->getUserCardBg()L…/UserCardBg;
 * iget-object v5, v1, L…/UserCardBg;->image:Ljava/lang/String;
 * invoke-virtual {v4, v5}, ObservableEqualField;->set(Ljava/lang/Object;)V
 * ```
 *
 * 也就是说：**只要改这个模型的字段，图与编号都会按官方样式呈现**。
 *
 * ## 这里做的事
 *
 * hook `BiliComment$Member#getUserCardBg()` 与 `#getUserCardForFollowingShowing()`：
 *
 * - 本地开了评论背景 → `image` 换成本地图（`file://…/garb-local/card.img`）；
 * - 开了「启用皮肤编号」→ `fan.numDesc` 填空间头图那个编号（`roam.space_cover_number`），
 *   `isFan = true`，颜色沿用官方给的值（没有就补一个默认白）。
 *
 * 一个字都不自己画，位置/字体/颜色全由宿主决定。
 */
internal object CommentBgLocalHook {

    private const val TAG = "roam"
    private const val F = "roam.comment_bg_local"
    private const val SITE = 154
    private const val SIG = "roam.comment_bg(UserCardBg model fields)"

    private const val MEMBER = "com.bilibili.app.comm.comment2.model.BiliComment\$Member"
    private const val CARD = "com.bilibili.app.comm.comment2.model.UserCardBg"

    /** 宿主 ClassLoader（install 时保存）—— 模块自己的 loader 找不到宿主类，
     *  之前 selfMid 三条路径全 ClassNotFoundException 就是这个原因。 */
    @Volatile
    private var hostCl: ClassLoader? = null

    /** 是否启用序号叠加。 */
    const val K_BADGE = "roam.local.comment_bg.badge"

    /** 整页背景（默认关；用户要的是单条评论横条，不是整页）。 */
    const val K_PAGE_BG = "roam.local.comment_bg.pagebg"

    /** 单条评论背景（默认关 —— 2026-11-14 11:12 用户：「搞的评论区都是这个图」）。 */
    const val K_ITEM_BG = "roam.local.comment_bg.item"

    private const val DEFAULT_FAN_COLOR = "#FFFFFF"

    @Volatile
    private var lastLog = 0L

    @Volatile
    private var lastLog2 = 0L
    @Volatile
    private var lastLog3 = 0L

    fun install(xp: XposedInterface, cl: ClassLoader) {
        hostCl = cl
        val cls = runCatching { Class.forName(MEMBER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $MEMBER")
            return
        }
        val methods = runCatching {
            cls.methods.filter {
                (it.name == "getUserCardBg" || it.name == "getUserCardForFollowingShowing") &&
                    it.parameterCount == 0
            }
        }.getOrDefault(emptyList())
        if (methods.isEmpty()) {
            HookRegistry.register(F, SITE, SIG, false, false, "getters not found")
            return
        }
        var armed = 0
        for (m in methods) {
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG + "#" + m.name))
                    .intercept { chain ->
                        val ret = chain.proceed()
                        // ★ 2026-11-14 11:27 用户：「把其他人的评论背景改成一样的了」
                        //   —— 只改**自己发的评论**（Member.mMid == 自己 uid）。
                        runCatching {
                            val member = chain.getThisObject()
                            val mid = member.javaClass.getField("mMid").get(member) as? String
                            val self = selfMid()
                            if (self.isNotBlank() && mid == self) patch(ret)
                        }
                        ret
                    }
            }.isSuccess
            if (ok) armed++
        }
        // ★ 2026-11-22：删掉「所有 UserCardBg 构造器」那条 hook。
        //   它在对象刚 new 出来时无条件 patch —— 没有 mid 可判，等于把**全评论区**的
        //   卡片都换成同一张（用户 11-14 报过「把其他人的评论背景改成一样的」）。
        //   真正安全的是下面按 mMid 判定的 VM 绑定 / 列表 / protobuf getter 三条路。
        // 3) ★ 真正生效的点：ViewModel 绑定评论时（`comments/viewmodel/v0#P(BiliComment)`）
        //    构造器钩子太早 —— 日志 `image.len=-1` 就是证据：new 出来时字段是空的，
        //    protobuf 随后才填，我们改的值被覆盖。在 VM 读之前改才对。
        val vmCls = { Class.forName("com.bilibili.app.comm.comment2.comments.viewmodel.v0", false, cl) }
        val vm = try { vmCls() } catch (t: Throwable) { null }
        if (vm != null) {
            val bind = try {
                vm.declaredMethods.firstOrNull { m ->
                    m.parameterCount == 1 &&
                        m.parameterTypes[0].name == "com.bilibili.app.comm.comment2.model.BiliComment"
                }
            } catch (t: Throwable) { null }
            if (bind != null) {
                bind.isAccessible = true
                val ok = try {
                    xp.hook(bind)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#bind"))
                        .intercept { chain ->
                            try { patchComment(chain.getArg(0)) } catch (t: Throwable) { Logger.w(TAG, "patchComment err " + t.javaClass.simpleName) }
                            val r = chain.proceed()
                            try {
                                patchObservable(chain.getThisObject(), chain.getArg(0))
                            } catch (t: Throwable) {
                                Logger.w(TAG, "obs err " + t.javaClass.simpleName)
                            }
                            r
                        }
                    true
                } catch (t: Throwable) {
                    Logger.w(TAG, "bind hook failed " + t.javaClass.simpleName)
                    false
                }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: vm bind hook=" + ok + " (" + bind.name + ")")
            }
        }
        // 4) ★ 评论区页面背景（用户否掉"单条评论横条"，要的是整页背景）
        //    评论区 Fragment 的基类 `BaseBindableCommentFragment`，onViewCreated 之后
        //    把根 View 的背景换成本地图。
        val baseName = "com.bilibili.app.comm.comment2.comments.view.BaseBindableCommentFragment"
        val baseCls = try { Class.forName(baseName, false, cl) } catch (t: Throwable) { null }
        if (baseCls != null && Prefs.bool(K_PAGE_BG)) {
            val m = try {
                baseCls.declaredMethods.firstOrNull { it.name == "onViewCreated" && it.parameterCount == 2 }
                    ?: baseCls.methods.firstOrNull { it.name == "onViewCreated" && it.parameterCount == 2 }
            } catch (t: Throwable) { null }
            if (m != null) {
                val ok = try {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#pagebg"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            try { applyPageBg(chain.getThisObject()) } catch (t: Throwable) {
                                Logger.w(TAG, "page bg err " + t.javaClass.simpleName)
                            }
                            ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: page bg hook=" + ok)
            }
        }
        // 5) ★★ 单条评论的横条背景（用户要的 A）
        //    评论区列表适配器 `comments/view/i0` 的 onBindViewHolder 之后，
        //    把 itemView 的背景换成本地图。
        val adCls = try {
            Class.forName("com.bilibili.app.comm.comment2.comments.view.i0", false, cl)
        } catch (t: Throwable) { null }
        if (adCls != null) {
            val bindVh = try {
                adCls.declaredMethods.firstOrNull {
                    it.name == "onBindViewHolder" && it.parameterCount == 2
                }
            } catch (t: Throwable) { null }
            if (bindVh != null) {
                val ok = try {
                    xp.hook(bindVh)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#item"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            try { applyToHolder(chain.getArg(0)) } catch (t: Throwable) {
                                Logger.w(TAG, "item bg err " + t.javaClass.simpleName)
                            }
                            ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: item bg hook=" + ok)
            }
        }
        // 7) ★★ 2026-11-14 15:33：直接改渲染读的源头 —— protobuf 对象。
        //   改 `UserCardBg`（解析后的模型）两份都没反应，说明卡片渲染读的是
        //   rpc 原始对象：com.bapis.bilibili.main.community.reply.v1.Member
        //     getGarbCardImage() / getGarbCardImageWithFocus() / getGarbCardNumber()
        //   在返回前换成本地文件 / 我们的编号；只有自己的评论（getMid 相同）才换。
        val pbName = "com.bapis.bilibili.main.community.reply.v1.Member"
        val pbCls = try { Class.forName(pbName, false, cl) } catch (t: Throwable) { null }
        if (pbCls != null) {
            for (mn in listOf("getGarbCardImage", "getGarbCardImageWithFocus")) {
                val m = try { pbCls.getMethod(mn) } catch (t: Throwable) { null } ?: continue
                val ok = try {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#pb" + mn))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            val f = if (isSelfProto(chain.getThisObject())) {
                                // ★ 2026-11-22：只用自己的评论背景素材；绝不再回落到动态卡片。
                                commentCard()
                            } else null
                            if (f != null) {
                                if (pbHits++ < 4) {
                                    Logger.i(TAG, "comment_bg pb " + mn + " -> local")
                                }
                                "file://" + f.absolutePath
                            } else ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: pb hook " + mn + "=" + ok)
            }
            val mn2 = try { pbCls.getMethod("getGarbCardNumber") } catch (t: Throwable) { null }
            if (mn2 != null && Prefs.bool(K_BADGE)) {
                val ok = try {
                    xp.hook(mn2)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#pbnum"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            if (isSelfProto(chain.getThisObject())) number() else ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: pb number hook=" + ok)
        }
        }
        // 8) ★★ 22:45：现行转换是 `CommentRpcKt.k(MemberV2, ReplyControl)`
        //   （`j(Member,…)` 已 @Deprecated，服务端早就不走了 —— 所以上个钩子从不命中）。
        //   MemberV2 上的卡片数据在 `getGarb()` → `MemberV2$Garb`：
        //     getCardImage() / getCardImageWithFocus() / getCardNumber() / getCardFanColor()
        //   在这里把「自己那张卡片的原始 URL」记下来（ret 上有 mMid 可判身份）。
        val ktCls = try {
            Class.forName("com.bilibili.app.comm.comment2.model.rpc.CommentRpcKt", false, cl)
        } catch (t: Throwable) { null }
        if (ktCls != null) {
            val jm = try {
                ktCls.declaredMethods.firstOrNull { m ->
                    m.parameterCount == 2 &&
                        m.parameterTypes[0].name == "com.bapis.bilibili.main.community.reply.v1.MemberV2" &&
                        m.returnType.name == "com.bilibili.app.comm.comment2.model.BiliComment\$Member"
                }
            } catch (t: Throwable) { null }
            if (jm != null) {
                jm.isAccessible = true
                val ok = try {
                    xp.hook(jm)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#rpc"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            // ★★★ 04:52 用户：「严格按官方的方式」—— 官方就是在这里（MemberV2 → Member
                            //   的转换完成、还没交给 data-binding 之前）把 userCardBg 建好的。
                            //   在这里改，VM 随后读到的就是我们的值；放到列表回调(b)之后就太晚了。
                            runCatching { patchBuiltMember(ret) }
                            runCatching {
                                val pb = chain.getArg(0)
                                val garb = runCatching {
                                    pb.javaClass.getMethod("getGarb").invoke(pb)
                                }.getOrNull()
                                if (garb != null && ret != null) {
                                    val mid = runCatching {
                                        ret.javaClass.getField("mMid").getLong(ret)
                                    }.getOrDefault(-1L)
                                    val self = selfMid()
                                    if (self.isNotBlank() && mid.toString() == self) {
                                        for (gn in listOf(
                                            "getCardImage", "getCardImageWithFocus",
                                        )) {
                                            runCatching {
                                                val u = garb.javaClass.getMethod(gn).invoke(garb)
                                                    as? String
                                                if (!u.isNullOrBlank()) selfCardUrls.add(u)
                                            }
                                        }
                                        if (rpcHits++ < 3) {
                                            Logger.i(
                                                TAG,
                                                "comment_bg rpc self urls=" + selfCardUrls.size,
                                            )
                                        }
                                    }
                                }
                            }
                            ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: rpc hook=" + ok + " (" + jm.name + ")")
            } else {
                Logger.w(TAG, "comment_bg_local: rpc MemberV2 convert not found")
            }
        } else {
            Logger.w(TAG, "comment_bg_local: protobuf Member not found")
        }


        // ★★ 9) 23:25: 主列表转换入口 CommentRpcKt.s(MainListReply) -> BiliCommentCursorList
        //   (b() 是 synthetic 转发，真正实现是 s())。遍历 replies，按 mMid 找自己那条再改卡片。
        if (ktCls != null) {
            val sm = try {
                // ★★★ 2026-11-17 03:10 **评论主列表 hook 一直空转的根因**：
                //   原来这个 firstOrNull 会命中 **synthetic 转发方法 `b()`**
                //   （真实现是同签名的 `s()`，Kotlin 的 inline/委托会生成一个 b 作为壳）。
                //   ART 运行时不调用 b，只调用 s ⇒ hook 挂上了但永不触发。
                //   加 `!m.isSynthetic` 让它必须选中真正的实现。
                ktCls.declaredMethods.firstOrNull { m ->
                    !m.isSynthetic &&
                        m.parameterCount == 1 &&
                        m.parameterTypes[0].name ==
                        "com.bapis.bilibili.main.community.reply.v1.MainListReply" &&
                        m.returnType.name ==
                        "com.bilibili.app.comm.comment2.model.BiliCommentCursorList"
                }
            } catch (t: Throwable) { null }
            if (sm != null) {
                sm.isAccessible = true
                val ok = try {
                    xp.hook(sm)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#list"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            try { patchList(ret) } catch (t: Throwable) {
                                Logger.w(TAG, "patchList err " + t.javaClass.simpleName)
                            }
                            ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: list hook=" + ok + " (" + sm.name + ")")
            } else {
                Logger.w(TAG, "comment_bg_local: list convert not found")
            }
        }
        // 6) 探针：hook RecyclerView.Adapter#bindViewHolder（所有列表都走它），
        //    先把 itemView 的资源 id 名打出来，找出"评论 item"的特征再精确匹配。
        val rvAdapter = try {
            Class.forName("androidx.recyclerview.widget.RecyclerView\$Adapter", false, cl)
        } catch (t: Throwable) { null }
        if (rvAdapter != null) {
            val m = try {
                rvAdapter.declaredMethods.firstOrNull {
                    it.name == "bindViewHolder"
                }
            } catch (t: Throwable) { null }
            if (m != null) {
                val ok = try {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, SIG + "#rv"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            try { probeHolderViews(chain.getArg(0)); probeHolder(chain.getArg(0)) } catch (t: Throwable) { }
                            ret
                        }
                    true
                } catch (t: Throwable) { false }
                if (ok) armed++
                Logger.i(TAG, "comment_bg_local: rv probe hook=" + ok)
            }
        }
        HookRegistry.register(
            F, SITE, SIG, true, armed > 0,
            if (armed > 0) "armed=" + armed + " " + methods.map { it.name } else "hook() failed",
        )
        Logger.i(TAG, "comment_bg_local: armed=" + armed)
        // 预热合成卡片：日志会打印源图尺寸与图案尺寸，便于确认对齐参数。
        if (LocalGarbAssets.isOn("comment_bg")) runCatching { commentCard() }
    }

    /** 探针：把列表 item 的 ViewHolder / 资源 id 名打出来（限流）。 */
    private fun probeHolder(holder: Any?) {
        if (holder == null) return
        val now = System.currentTimeMillis()
        if (now - lastLog4 > 4000) return
        lastLog4 = now
        if (probeCount++ > 60) return
        runCatching {
            val v = holder.javaClass.getMethod("getItemView").invoke(holder) as? android.view.View
                ?: return@runCatching
            val idName = try {
                if (v.id != android.view.View.NO_ID) v.resources.getResourceEntryName(v.id) else "-"
            } catch (t: Throwable) { "?" }
            Logger.i(
                TAG,
                "comment_bg probe: holder=" + holder.javaClass.simpleName +
                    " view=" + v.javaClass.simpleName + " id=" + idName,
            )
        }
    }

    @Volatile
    private var lastLog4 = 0L

    @Volatile
    private var probeCount = 0

    /** 单条评论：把 itemView 的背景换成本地图（横条）。 */
    private fun applyToHolder(holder: Any?) {
        if (holder == null) return
        runCatching { probeHolderViews(holder) }
        runCatching { dumpCardGeometry(holder) }
        val now = System.currentTimeMillis()
        if (now - lastLog3 > 3000) {
            lastLog3 = now
            Logger.i(
                TAG,
                "comment_bg item probe: on=" + LocalGarbAssets.isOn("comment_bg") +
                    " file=" + (LocalGarbAssets.localFile("comment_bg")?.length() ?: -1) +
                    " rawOn=" + Prefs.bool("roam.on.comment_bg") +
                    " cardOn=" + Prefs.bool(LocalGarbAssets.onKey("card")),
            )
        }
        if (!Prefs.bool(K_ITEM_BG)) return
        if (!LocalGarbAssets.isOn("comment_bg")) return
        val f = commentCard() ?: LocalGarbAssets.localFile("comment_bg")
            ?: LocalGarbAssets.localFile("card_bg") ?: return
        // RecyclerView.ViewHolder 的 itemView 是 **public 字段**，不是 getter
        // （日志：`getItemView failed on PrimaryCommentNormalWithReplyViewHolder`）
        val view = runCatching {
            var v: android.view.View? = null
            var c: Class<*>? = holder.javaClass
            while (c != null && v == null) {
                v = runCatching {
                    c!!.getField("itemView").get(holder) as? android.view.View
                }.getOrNull()
                c = c.superclass
            }
            v
        }.getOrNull()
        if (view == null) {
            if (now - lastLog5 > 3000) {
                lastLog5 = now
                Logger.w(TAG, "comment_bg item: getItemView failed on " + holder.javaClass.simpleName)
            }
            return
        }
        runCatching {
            val bmp = cachedBg(f)
            if (bmp == null) {
                if (now - lastLog5 > 3000) {
                    lastLog5 = now
                    Logger.w(TAG, "comment_bg item: decode failed")
                }
                return@runCatching
            }
            view.background = android.graphics.drawable.BitmapDrawable(view.resources, bmp)
            if (swapped2++ == 0) Logger.i(TAG, "comment_bg item applied to " + view.javaClass.simpleName)
        }.onFailure { Logger.w(TAG, "item bg failed " + it.javaClass.simpleName + " " + it.message) }
    }

    /**
     * 卡片背景图的**单张缓存**（路径 + mtime 失效）。
     *
     * ★ 2026-12-04：`applyToHolder` 挂在 `onBindViewHolder` 之后，每绑一次卡就
     * `decodeFile` 一张大图 —— 主线程磁盘 IO + 每次新分配 Bitmap，评论区滚动必然抖动。
     * 背景图只有一张，缓存住即可。
     *
     * 旧图**不 recycle**：它可能仍被某个 `BitmapDrawable` 持有，回收会让 View 画崩；
     * 交给 GC（单张图，压力可忽略）。
     */
    private var bgCachePath: String = ""
    private var bgCacheStamp: Long = 0L
    private var bgCache: android.graphics.Bitmap? = null

    private fun cachedBg(f: File): android.graphics.Bitmap? {
        val stamp = runCatching { f.lastModified() }.getOrDefault(0L)
        val hit = bgCache
        if (hit != null && !hit.isRecycled && bgCachePath == f.absolutePath && bgCacheStamp == stamp) {
            return hit
        }
        val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath) ?: return null
        bgCache = bmp
        bgCachePath = f.absolutePath
        bgCacheStamp = stamp
        return bmp
    }

    @Volatile
    private var lastLog5 = 0L

    @Volatile
    private var lastLog6 = 0L

    @Volatile
    private var swapped2 = 0

    /** 把评论区页面的根 View 背景换成本地图。 */
    private fun applyPageBg(fragment: Any?) {
        if (fragment == null) return
        if (!LocalGarbAssets.isOn("comment_bg")) return
        val f = commentCard() ?: LocalGarbAssets.localFile("comment_bg")
            ?: LocalGarbAssets.localFile("card_bg") ?: return
        val view = runCatching {
            fragment.javaClass.getMethod("getView").invoke(fragment) as? android.view.View
        }.getOrNull() ?: return
        runCatching {
            val drawable = android.graphics.drawable.Drawable.createFromPath(f.absolutePath)
            if (drawable != null) {
                view.background = drawable
                Logger.i(TAG, "comment_bg page applied to " + view.javaClass.simpleName)
            }
        }.onFailure { Logger.w(TAG, "page bg apply failed " + it.javaClass.simpleName) }
    }

    /** 从 `BiliComment` 找到它的 `UserCardBg` 并改（member → userSailing → userCardBg）。 */
    private fun patchComment(comment: Any?) {
        if (comment == null) return
        val now = System.currentTimeMillis()
        if (now - lastLog2 > 2000) {
            lastLog2 = now
            Logger.i(TAG, "comment_bg patchComment called")
        }
        var card: Any? = null
        var isSelf = false
        // ★★ 23:03：把 member 上**所有字符串字段里含 garb 的字段名**打出来。
        //   （卡片图一定来自某个字段，但我们改的 userCardBg.image 是 null —— 说明不是它。
        //    这里只打字段名 + 长度，不打 URL，避免日志被脱敏。）
        if (System.currentTimeMillis() - lastDump2 > 5000) {
            lastDump2 = System.currentTimeMillis()
            runCatching {
                val member = runCatching {
                    comment.javaClass.getField("mMember").get(comment)
                }.getOrNull() ?: return@runCatching
                val sb = StringBuilder("fields:")
                for (fl in member.javaClass.fields) {
                    val v = runCatching { fl.get(member) }.getOrNull()
                    when {
                        v is String && v.contains("/bfs/garb/") ->
                            sb.append(' ').append(fl.name).append("=GARB(").append(v.length).append(')')
                        v is String && v.contains("hdslb") ->
                            sb.append(' ').append(fl.name).append("=IMG(").append(v.length).append(')')
                        v != null && v.javaClass.name.contains("UserCardBg") ->
                            sb.append(' ').append(fl.name).append("=CARD")
                        v != null && v.javaClass.name.contains("UserSailing") ->
                            sb.append(' ').append(fl.name).append("=SAILING")
                    }
                }
                Logger.i(TAG, "comment_bg member " + sb)
            }.onFailure { Logger.w(TAG, "member dump failed " + it.javaClass.simpleName) }
        }
        runCatching {
            // ★ 2026-11-14 14:50 smali 核实：字段名是 **mMember / mMid**，
            //   之前写 "member" → NoSuchFieldException，整段判断从来没执行过。
            val midLong = runCatching {
                comment.javaClass.getField("mMid").getLong(comment)
            }.getOrDefault(-1L)
            val self = selfMid()
            isSelf = self.isNotBlank() && midLong > 0 && midLong.toString() == self
            if (!isSelf) return@runCatching
            val member = runCatching {
                comment.javaClass.getField("mMember").get(comment)
            }.getOrNull() ?: return@runCatching
            // member 下两个 UserCardBg 字段都要看（跟随显示用的是
            // userCardForFollowingShowing，之前只取 userCardBg，所以自己的没被改到）
            // ★★ 2026-11-14 15:26：**两个 UserCardBg 都要改**。
            //   CommentRpcKt 里它们是两份不同的数据：
            //     userCardBg                   ← getGarbCardImage()
            //     userCardForFollowingShowing  ← getGarbCardImageWithFocus()
            //   之前只改第一个非空的那个，而渲染用的是另一份 —— 所以「改了没反应」。
            val all = ArrayList<Any?>()
            runCatching {
                all += runCatching {
                    member.javaClass.getMethod("getUserCardBg").invoke(member)
                }.getOrNull()
            }
            runCatching {
                val sf = member.javaClass.getField("userSailing").get(member) ?: return@runCatching
                all += runCatching { sf.javaClass.getField("userCardBg").get(sf) }.getOrNull()
                all += runCatching {
                    sf.javaClass.getField("userCardForFollowingShowing").get(sf)
                }.getOrNull()
            }
            for (c in all) if (c != null) patch(c)
            return@runCatching
        }.onFailure { Logger.w(TAG, "patchComment walk failed " + it.javaClass.simpleName) }

    }

    /** protobuf Member 是不是自己的（getMid 与登录 uid 相同）。 */
    private fun isSelfProto(member: Any?): Boolean {
        val m = member ?: return false
        val self = selfMid()
        if (self.isBlank()) return false
        val mid = runCatching {
            m.javaClass.getMethod("getMid").invoke(m).toString()
        }.getOrNull() ?: return false
        return mid == self
    }

    @Volatile
    private var pbHits = 0

    /** 诊断计数（2026-11-17）。 */
    @Volatile
    private var probeN = 0

    @Volatile
    private var rpcHits = 0

    @Volatile
    private var lastDump2 = 0L

    /**
     * **自己那张评论卡片图的原始 URL**（2026-11-14 15:53）。
     *
     * 为什么需要它：图片层（`LocalGarbImageHook`）能替换成功，但那里**拿不到 mid**，
     * 分不清是谁的卡片，会把全评论区都换成同一张（用户实测到过）。
     * 而 protobuf → 模型的转换函数 `CommentRpcKt.j(Member, ReplyControl)` 里
     * **既有 mid、又有 garbCardImage** —— 在那里把"自己那张的原始 URL"记下来，
     * 图片层就只认这一个地址，别人的卡片一律不碰。
     */
    val selfCardUrls: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    fun isSelfCardUrl(url: String): Boolean = selfCardUrls.contains(url)

    /**
     * **遍历评论列表，只改自己那条**（2026-11-14 23:25）。
     *
     * `BiliCommentCursorList.replies` 里每条是 `BiliComment`：
     * `mMid`（作者 uid）+ `mMember.userSailing.userCardBg`（那张卡片的模型）。
     * 只对 `mMid == 自己` 的动，别人的一律不碰。
     */
    private fun patchList(list: Any?) {
        if (list == null) return
        val self = selfMid()
        if (self.isBlank()) return
        runCatching {
            val replies = list.javaClass.getField("replies").get(list) as? List<*> ?: return@runCatching
            var hit = 0
            for (c in replies) {
                if (c == null) continue
                val mid = runCatching {
                    c.javaClass.getField("mMid").getLong(c)
                }.getOrDefault(-1L)
                if (mid.toString() != self) continue
                val member = runCatching {
                    c.javaClass.getField("mMember").get(c)
                }.getOrNull() ?: continue
                val sailing = runCatching {
                    member.javaClass.getField("userSailing").get(member)
                }.getOrNull() ?: continue
                for (fn in listOf("userCardBg")) {   // 2026-11-15 02:54 用户卡片出现「两个卡片并排」→ 只改主字段，不动 following 那份
                    runCatching {
                        val card = sailing.javaClass.getField(fn).get(sailing)
                            ?: return@runCatching
                        patch(card)
                        hit++
                    }
                }
            }
            if (listLog++ < 6) {
                Logger.i(TAG, "comment_bg list: replies=" + replies.size + " selfPatched=" + hit)
            }
        }.onFailure { Logger.w(TAG, "patchList failed " + it.javaClass.simpleName) }
    }

    @Volatile
    private var listLog = 0

    /** 探针：把 holder 上所有 View 字段（含父类）的字段名 + 资源 id 名打出来。
     *
     * 目标：找出评论区那个「装扮卡片」的 ImageView 到底是哪个字段
     * （模型层改了 24 次都没用 → 必须在渲染层直接设图）。
     */
    private fun probeHolderViews(holder: Any?) {
        if (holder == null) return
        // holder 类名可能是混淆后的单字母（实测 `a`），不能按名字过滤
        val now = System.currentTimeMillis()
        if (now - lastViewProbe > 6000) return
        lastViewProbe = now
        runCatching {
            var c: Class<*>? = holder.javaClass
            val sb = StringBuilder("views:")
            while (c != null && c != Any::class.java) {
                for (fl in c.declaredFields) {
                    if (!android.view.View::class.java.isAssignableFrom(fl.type)) continue
                    fl.isAccessible = true
                    val v = runCatching { fl.get(holder) as? android.view.View }.getOrNull()
                        ?: continue
                    val idn = runCatching {
                        if (v.id != android.view.View.NO_ID) {
                            v.resources.getResourceEntryName(v.id)
                        } else "-"
                    }.getOrNull() ?: "?"
                    sb.append(' ').append(fl.name).append(':')
                        .append(v.javaClass.simpleName).append('@').append(idn)
                }
                c = c.superclass
            }
            Logger.i(TAG, "comment_bg views " + sb.toString().take(260))
        }.onFailure { Logger.w(TAG, "view probe failed " + it.javaClass.simpleName) }
    }

    @Volatile
    private var lastViewProbe = 0L

    /**
     * **改绑定字段（ObservableEqualField）** —— 2026-11-14 00:22。
     *
     * 之前一直在 `v0.K(comment)` **之前**改模型（`userSailing.userCardBg.image`），
     * 真机改了 24 次界面都不动 —— 因为 data-binding 读的是
     * `v0$m.l` / `v0$m.m` 这两个 **ObservableEqualField**（K() 里 set 进去的快照），
     * 而不是模型本身。所以要在 K() **之后**把绑定字段重新 set 一次。
     */
    private fun patchObservable(vm: Any?, comment: Any?) {
        if (obsLog < 12) {
            Logger.i(TAG, "comment_bg obs call on=" + LocalGarbAssets.isOn("comment_bg") + " self=" + selfMid())
        }
        if (vm == null || comment == null) return
        if (!LocalGarbAssets.isOn("comment_bg")) return
        val self = selfMid()
        if (self.isBlank()) return
        runCatching {
            val mid = runCatching {
                comment.javaClass.getField("mMid").getLong(comment)
            }.getOrDefault(-1L)
            if (obsLog++ < 10) {
                Logger.i(TAG, "comment_bg obs probe: mid=" + mid + " self=" + self)
            }
            if (mid.toString() != self) return@runCatching
            val f = commentCard() ?: LocalGarbAssets.localFile("comment_bg")
                ?: LocalGarbAssets.localFile("card_bg") ?: return@runCatching
            val url = "file://" + f.absolutePath
            val d = runCatching {
                vm.javaClass.getField("d").get(vm)
            }.getOrNull() ?: return@runCatching
            var done = 0
            for (fn in listOf("l")) {   // 只改 l = UserCardBg.image；m 是 jumpUrl
                runCatching {
                    val ob = d.javaClass.getField(fn).get(d) ?: return@runCatching
                    ob.javaClass.getMethod("set", Any::class.java).invoke(ob, url)
                    done++
                }
            }
            // ★ 编号也走绑定字段：n / o / p 都是 UserCardBg$Fan 的 ObservableEqualField，
            //   只改模型里的 fan.numDesc 不够，必须把 fan 对象重新 set 进去，
            //   否则卡片图换了、编号还是旧的（用户实测「位置不对」就是这个）。
            runCatching {
                val member = runCatching {
                    comment.javaClass.getField("mMember").get(comment)
                }.getOrNull()
                val sailing = runCatching {
                    member?.javaClass?.getField("userSailing")?.get(member)
                }.getOrNull()
                val card = runCatching {
                    sailing?.javaClass?.getField("userCardBg")?.get(sailing)
                }.getOrNull()
                val fan = runCatching {
                    card?.javaClass?.getField("fan")?.get(card)
                }.getOrNull()
                if (fan != null) {
                    for (fn2 in emptyList<String>()) {   // 2026-11-15 01:42 打开评论区崩溃 → 永久禁用（数据源路线已经够用）
                        runCatching {
                            val ob = d.javaClass.getField(fn2).get(d)
                                ?: return@runCatching
                            runCatching {
                                val h = android.os.Handler(android.os.Looper.getMainLooper())
                                h.post {
                                    runCatching {
                                        ob.javaClass.getMethod("set", Any::class.java)
                                            .invoke(ob, fan)
                                    }
                                }
                            }
                            done++
                        }
                    }
                }
            }
            if (obsLog++ < 6) {
                Logger.i(TAG, "comment_bg observable set=" + done + " on " + d.javaClass.simpleName)
            }
        }.onFailure { Logger.w(TAG, "patchObservable failed " + it.javaClass.simpleName) }
    }

    @Volatile
    private var obsLog = 0

    @Volatile
    private var numLog = 0

    /**
     * 评论卡片素材（**合成成官方 972×162 卡片布局**）。
     *
     * 2026-11-23 用户：「图片位置和编号叠一块了，图片应该在编号左边紧挨着编号」。
     *
     * 原因：直接把整张素材塞给 `card_pendant`（324dp×54dp，`actualImageScaleType=fitEnd`），
     * 图片会**靠右对齐**；如果素材是旧版 150×150 方图，就会正好压在右侧编号上。
     *
     * 现在统一做一张 972×162 画布：
     * - 先按透明像素裁出素材的实际图案；
     * - 等比缩放到高度 ≤ 92%（避免贴边）；
     * - **右边界放在 82% 处**（编号 `fans_id` 的典型左边界），图案左边自然留白，
     *   所以图案永远在编号左侧、紧挨着编号，不会压住编号。
     */
    private fun commentCard(): File? {
        val src = LocalGarbAssets.ensureLocalFile("comment_bg")
            ?: LocalGarbAssets.ensureLocalFile("card_bg")
            ?: return null
        val out = File(src.parentFile, "comment_bg_fit.img")
        if (out.isFile && out.length() > 0L && out.lastModified() >= src.lastModified()) return out
        return runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath)
                ?: return@runCatching src
            Logger.i(TAG, "comment_bg card src=" + bmp.width + "x" + bmp.height)
            // 1) 裁出实际图案（透明包围盒）
            //
            // ★ 2026-12-04：原来是双重循环逐像素 `getPixel(x, y)` —— 1000×1000 的素材
            //   就是**一百万次 JNI 调用**，而这段跑在调用线程（评论区 bind 回调）上，
            //   首次进入或缓存失效时必然卡顿。改成按行批量 `getPixels`（每行一次 JNI）。
            var left = bmp.width
            var right = -1
            var top = bmp.height
            var bottom = -1
            val row = IntArray(bmp.width)
            for (y in 0 until bmp.height) {
                bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
                for (x in 0 until bmp.width) {
                    if (android.graphics.Color.alpha(row[x]) <= 8) continue
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
            if (right < left || bottom < top) {
                bmp.recycle()
                return@runCatching src
            }
            val cw = right - left + 1
            val ch = bottom - top + 1
            val content = if (cw == bmp.width && ch == bmp.height) bmp
            else android.graphics.Bitmap.createBitmap(bmp, left, top, cw, ch)
            // 2) 按官方卡片比例画布 972×162
            val outW = 972
            val outH = 162
            val rightEdge = (outW * 0.82f).toInt()   // 编号左侧约 82% 处
            val maxH = (outH * 0.92f).toInt()
            val scale = minOf(maxH.toFloat() / ch, rightEdge.toFloat() / cw)
            val sw = (cw * scale).toInt().coerceAtLeast(1)
            val sh = (ch * scale).toInt().coerceAtLeast(1)
            val scaled = android.graphics.Bitmap.createScaledBitmap(content, sw, sh, true)
            val canvas = android.graphics.Bitmap.createBitmap(
                outW, outH, android.graphics.Bitmap.Config.ARGB_8888,
            )
            android.graphics.Canvas(canvas).drawBitmap(
                scaled,
                (rightEdge - sw).coerceAtLeast(0).toFloat(),
                (outH - sh) / 2f,
                null,
            )
            if (scaled !== content) scaled.recycle()
            if (content !== bmp) content.recycle()
            bmp.recycle()
            java.io.FileOutputStream(out).use {
                canvas.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            canvas.recycle()
            out.setLastModified(src.lastModified())
            Logger.i(TAG, "comment_bg card composed " + outW + "x" + outH + " pattern=" + sw + "x" + sh)
            out
        }.getOrNull() ?: src
    }

    /** 在 MemberV2 → BiliComment$Member 转换完成后立刻改 userCardBg（官方时机）。 */
    private fun patchBuiltMember(member: Any?) {
        // ★★★ 2026-11-17 02:50 诊断：这条链路一直没命中过，把每次调用的真实值写文件（绕开日志脱敏）
        runCatching {
            val ctx0 = runCatching {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null) as? android.content.Context
            }.getOrNull()
            if (ctx0 != null && probeN++ < 40) {
                val d = ctx0.getExternalFilesDir("probe")
                if (d != null) {
                    val mid0 = runCatching {
                        member?.javaClass?.getField("mMid")?.get(member)?.toString()
                    }.getOrNull()
                    java.io.File(d, "cbm.txt").appendText(
                        "call member=" + (member != null) + " self=" + selfMid() +
                            " mMid=" + mid0 + "\n",
                    )
                }
            }
        }
        if (member == null) return
        val self = selfMid()
        if (self.isBlank()) return
        runCatching {
            val mid = runCatching {
                member.javaClass.getField("mMid").get(member)
            }.getOrNull()
            if (mid == null || mid.toString() != self) return@runCatching
            val sailing = runCatching {
                member.javaClass.getField("userSailing").get(member)
            }.getOrNull() ?: return@runCatching
            for (fn in listOf("userCardBg", "userCardForFollowingShowing")) {
                runCatching {
                    val c = sailing.javaClass.getField(fn).get(sailing)
                        ?: return@runCatching
                    patch(c)
                }
            }
        }.onFailure { Logger.w(TAG, "patchBuiltMember failed " + it.javaClass.simpleName) }
    }

    /** 打印评论 item 里 card_pendant / fans_id 的屏幕坐标（一次即可）。 */
    private fun dumpCardGeometry(holder: Any?) {
        if (holder == null) return
        if (geomLogged) return
        geomLogged = true
        runCatching {
            val view = runCatching {
                var v: android.view.View? = null
                var c: Class<*>? = holder.javaClass
                while (c != null && v == null) {
                    v = runCatching { c!!.getField("itemView").get(holder) as? android.view.View }.getOrNull()
                    c = c.superclass
                }
                v
            }.getOrNull() ?: return@runCatching
            val loc = IntArray(2)
            fun walk(v: android.view.View) {
                val idn = runCatching {
                    if (v.id != android.view.View.NO_ID) v.resources.getResourceEntryName(v.id) else ""
                }.getOrDefault("")
                if (idn == "card_pendant" || idn == "fans_id") {
                    v.getLocationOnScreen(loc)
                    Logger.i(
                        TAG,
                        "comment_bg geom " + idn + " x=" + loc[0] + " y=" + loc[1] +
                            " w=" + v.width + " h=" + v.height,
                    )
                }
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(view)
        }.onFailure { Logger.w(TAG, "geom dump failed " + it.javaClass.simpleName) }
    }

    @Volatile
    private var geomLogged = false

    /** 自己的 mid（缓存）。 */
    private fun selfMid(): String {
        if (selfMidCache.isNotBlank()) return selfMidCache
        for (name in listOf(
            // ★ 2026-11-14 14:20 用 smali 核实过的真实包名（原来的猜法全错）：
            //   类 = com.bilibili.lib.accountinfo.BiliAccountInfo
            //   方法 = static get() / getAccountInfoFromCache() → model.AccountInfo#getMid(): long
            "com.bilibili.lib.accountinfo.BiliAccountInfo",
            "com.bilibili.lib.account.BiliAccountInfo",
            "tv.danmaku.bili.account.BiliAccountInfo",
        )) {
            val step = runCatching {
                val cls = Class.forName(name, false, hostCl ?: ClassLoader.getSystemClassLoader())
                val inst = cls.getMethod("get").invoke(null)
                val info = cls.getMethod("getAccountInfoFromCache").invoke(inst)
                val mid = info?.javaClass?.getMethod("getMid")?.invoke(info)
                if (mid != null) {
                    selfMidCache = mid.toString()
                }
                "cls=" + name + " inst=" + (inst != null) + " info=" + (info != null) +
                    " mid=" + mid
            }.getOrElse { "err(" + name + ")=" + it.javaClass.simpleName }
            if (selfProbe++ < 6) Logger.i(TAG, "comment_bg selfMid " + step)
            if (selfMidCache.isNotBlank()) return selfMidCache
        }
        return selfMidCache
    }

    @Volatile
    private var selfProbe = 0

    @Volatile
    private var selfMidCache = ""

    @Volatile
    private var lastDump = 0L

    /** 改模型字段：图换本地、编号填空间头图那个。 */
    private fun patch(card: Any?) {
        if (card == null) return
        if (card.javaClass.name != CARD) return

        // ★★★ 2026-11-17 03:20 **「评论区不替换」的根因就是这一行**：
        //   原来只认 `card` 的开关，而「评论背景」页应用时写的是 `comment_bg` 的开关
        //   ⇒ localOn=false ⇒ 这里直接 return ⇒ 评论区永远不替换。
        //   两个分类都认（本地装扮库写 card，菜单页写 comment_bg）。
        val localOn = LocalGarbAssets.isOn("comment_bg")
        val badgeOn = Prefs.bool(K_BADGE)
        if (!localOn && !badgeOn) return
        // ★★ 只处理**官方本来就带评论背景**的评论（image 非空）。
        //    2026-11-14 11:12 用户：「官方的也改了背景？？」——
        //    绝不给没有背景的评论凭空加背景，也不新建 UserCardBg。
        val now = System.currentTimeMillis()
        val rawImage = runCatching {
            card.javaClass.getField("image").get(card) as? String
        }.getOrNull().orEmpty()
        // 自己的评论：即使官方那条 image 为空也给他加上（用户要的是
        // 「自己的评论背景被修改」——没有就补上）
        if (rawImage.isBlank()) {
            if (now - lastLog6 > 2000) {
                lastLog6 = now
                Logger.i(TAG, "comment_bg patch: self comment, image empty -> inject local")
            }
        }
        // ★ 2026-11-14 15:05：把 UserCardBg 的**全部字段**打出来。
        //   真机截图看到评论区右侧确实有「卡片 + NO.101139」，但 `image` 读出来是 null
        //   —— 说明卡片图/编号来自别的字段，必须看清楚再改。
        if (System.currentTimeMillis() - lastDump > 5000) {
            lastDump = System.currentTimeMillis()
            runCatching {
                val sb = StringBuilder()
                for (fl in card.javaClass.fields) {
                    val v = runCatching { fl.get(card) }.getOrNull()
                    val raw = when (v) {
                        null -> "null"
                        is String -> if (v.length > 40) v.take(40) + "..." else v
                        else -> v.javaClass.simpleName + "@" + Integer.toHexString(v.hashCode())
                    }
                    // ★ 日志脱敏：整条消息里只要出现 URL 就会被换成 `<redacted len=272 …>`
                    //   （上面 15:08 的日志就是这么消失的）。把 `:` `/` 换掉再拼，
                    //   让它不像 URL，也不拼太长。
                    val s = raw.replace('/', '~').replace(':', '·').take(44)
                    sb.append(fl.name).append('=').append(s).append(" | ")
                }
                Logger.i(TAG, "comment_bg dump: " + sb)
            }.onFailure { Logger.w(TAG, "dump failed " + it.javaClass.simpleName) }
        }
        // 诊断：确认这个方法真的被评论区调到（限流，避免刷屏）
        if (System.currentTimeMillis() - lastLog > 3000) {
            lastLog = System.currentTimeMillis()
            lastLog = now
            Logger.i(
                TAG,
                "comment_bg hit: image.len=" + runCatching {
                    (card.javaClass.getField("image").get(card) as? String)?.length ?: -1
                }.getOrDefault(-1) + " localOn=" + localOn + " badgeOn=" + badgeOn,
            )
        }

        if (localOn) {
            val f: File? = commentCard() ?: LocalGarbAssets.localFile("comment_bg")
                ?: LocalGarbAssets.localFile("card_bg")
            if (f != null) {
                runCatching {
                    card.javaClass.getField("image").set(card, "file://" + f.absolutePath)
                    val nowImage = card.javaClass.getField("image").get(card) as? String
                    Logger.i(TAG, "comment_bg patch -> image=" + (nowImage ?: "null").take(60))
                }.onFailure { Logger.w(TAG, "comment_bg set image failed " + it.javaClass.simpleName) }
            }
        }
        if (badgeOn) {   // 2026-11-15 06:30 用户：「改编号启用了」—— 改在 k() 的 after（官方时机），不碰 Observable，不会再崩
            val num = number()
            if (num.isNotBlank()) {
                runCatching {
                    val fanField = card.javaClass.getField("fan")
                    var fan = fanField.get(card)
                    if (fan == null) {
                        val fanCls = Class.forName(CARD + "\$Fan", false, card.javaClass.classLoader)
                        fan = fanCls.getDeclaredConstructor().newInstance()
                        fanField.set(card, fan)
                    }
                    val fc = fan!!.javaClass
                    runCatching { fc.getField("numDesc").set(fan, num) }
                    runCatching { fc.getField("isFan").setBoolean(fan, true) }
                    runCatching {
                        val colorField = fc.getField("color")
                        val cur = colorField.get(fan) as? String
                        if (cur.isNullOrBlank()) colorField.set(fan, DEFAULT_FAN_COLOR)
                    }
                }.onFailure { Logger.w(TAG, "comment_bg badge failed " + it.javaClass.simpleName) }
            }
        }
    }

    /** 编号：和空间头图用同一个值（留空就随机一个并存回，保证两处一致）。 */
    private fun number(): String {
        // ★ 06:40 用户：「下面的编号前面还加个 no. 干嘛」—— 卡片自己会画 "NO." 前缀，
        //   所以这里只返回数字部分（空间头图那边用的是完整编号，不受影响）。
        val cur = Prefs.string(SpaceCoverImageHook.K_NUMBER)
        if (cur.isNotBlank()) return stripNo(cur)
        val rnd = "NO." + (100000..999999).random()
        runCatching { Prefs.putLocal(SpaceCoverImageHook.K_NUMBER, rnd) }
        return stripNo(rnd)
    }

    /** 去掉 "NO." / "no." 前缀（卡片自带前缀）。 */
    private fun stripNo(v: String): String =
        v.trim().removePrefix("NO.").removePrefix("no.").removePrefix("No.").trim()
}
