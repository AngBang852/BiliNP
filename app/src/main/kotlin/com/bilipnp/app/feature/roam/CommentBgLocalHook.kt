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
        // ★ 2026-12-08：**不写死卡号**（换手机/换账号会失效）。
        //   旧版本曾预填过随机占位 `146616`，与真实卡号对不上 ⇒ 卡面映射永远不命中。
        //   这里只清理旧占位；真实卡号由 [installProtoCardRecorder] 从自己评论的
        //   `ReplyInfo#getMemberV2().getGarb().getCardNumber()` **自动学习**写回。
        runCatching {
            val cur = Prefs.string(K_CARD_NUMBER).trim()
            if (cur == "146616") {
                Prefs.putLocal(K_CARD_NUMBER, "")
                Logger.i(TAG, "comment_bg: cleared legacy placeholder card number")
            }
        }
        // ★ 2026-12-07：`SelfMid` 是统一实现的 mid 取法（空间头图也在用），
        //   这里同步宿主 ClassLoader，`selfMid()` 取不到时兜底走它。
        runCatching { SelfMid.install(cl) }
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
                            // ★ 2026-12-08 诊断：确认这条 protobuf getter 到底有没有被调到。
                            val self0 = isSelfProto(chain.getThisObject())
                            if (pbProbe.incrementAndGet() <= 3) {
                                probe("comment_bg.txt", "pb " + mn + " hit self=" + self0)
                            }
                            val f = if (self0) {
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
        // ★★ 2026-12-07 评论头像挂件：钩 `BiliComment#getPendant()`（渲染唯一入口）。
        runCatching { installCommentPendantGetter(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg pendant getter failed " + it.javaClass.simpleName) }
        // ★★ 2026-12-08 评论卡片绑定入口：`viewmodel/l#e(BiliComment)` 是 9.21 里
        //   唯一读 `Member#getUserCardBg()` 并写 data-binding 字段的地方 ⇒ 在它之前改模型。
        runCatching { installBinderHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg binder failed " + it.javaClass.simpleName) }
        // ★★ 2026-12-08 Compose 图片层：与头像挂件同一套（takeImageUrl 精确命中）。
        runCatching { installComposeImageHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg compose hook failed " + it.javaClass.simpleName) }
        // ★★ 2026-12-08 `isNet()`：让 `file://` 走本地分支（否则被当网络地址请求，必然失败）
        runCatching { installIsNetHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg isNet hook failed " + it.javaClass.simpleName) }
        // ★★★ 2026-12-08 **数据层替换**（定案）：`kt50.C` 是 protobuf → Compose 的唯一转换点。
        //   在这里改 `MemberV2.userSailing.cardBg.image`，下游拿到的就是本地图 ——
        //   不依赖图片层、不依赖 URL 学习、不会误伤别人。
        runCatching { installConverterHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg converter hook failed " + it.javaClass.simpleName) }
        // ★★★ 2026-12-08 **卡面数据反序列化入口**（编号即身份，最精确）：
        //   `DigitalDecorationData_JsonDescriptor#constructWith` 每张卡必过，
        //   参数里带 `Fan.numDesc`（编号）——只有自己的卡编号才匹配。
        runCatching { installDecorationHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg decoration hook failed " + it.javaClass.simpleName) }
        // ★★★ 2026-12-08 **主评论列表的数字装扮卡映射入口**（`b880.a`）：
        //   参数里带卡面图与编号，按编号匹配 —— 这是最终能精确命中自己那张卡的入口。
        runCatching { installCardMapperHook(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg card mapper hook failed " + it.javaClass.simpleName) }
        // ★★ 2026-12-08 protobuf 回包识别：9.21 评论区是 comment3 Compose，
        //   模型层（getUserCardBg / getFace / viewmodel.l#e）全部零命中，
        //   只能从 MemberV2 的 protobuf 里认出「我自己的卡面 URL」。
        runCatching { installProtoCardRecorder(xp, cl) }
            .onFailure { Logger.w(TAG, "comment_bg proto recorder failed " + it.javaClass.simpleName) }
        // 预先把「自己的官方卡面 URL」记进来（装扮 JSON 里就有）。
        runCatching { refreshSelfCardUrls() }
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

    /** protobuf getter 命中次数（诊断，2026-12-08）。 */
    private val pbProbe = java.util.concurrent.atomic.AtomicInteger(0)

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

    /**
     * 图片请求的 URL 是不是**自己那张评论卡片**的官方地址。
     *
     * ★ 2026-12-07：宿主加载图片时会带缩放后缀（`@144w_144h_85q…`）或查询串，
     *   精确 `contains` 必然落空（头像挂件那边踩过同一个坑），这里按
     *   「去掉 `?` 与 `@` 后缀后的基址」比对。
     */
    fun isSelfCardUrl(url: String): Boolean {
        if (url.isBlank()) return false
        if (selfCardUrls.contains(url)) return true
        val base = url.substringBefore('?').substringBefore('@')
        if (base.isBlank()) return false
        // ★ 2026-12-08：同一张素材在套装接口里可能出现在 `/bfs/garb/item/` 与
        //   `/bfs/garb/open/` 两种路径下 —— 只比文件名（hash.ext）才不会漏。
        val name = base.substringAfterLast('/')
        for (u in selfCardUrls) {
            if (u == base) return true
            if (u.substringBefore('?').substringBefore('@') == base) return true
            if (name.isNotBlank() && u.substringAfterLast('/') == name) return true
        }
        return false
    }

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
        // ★ 2026-12-07：合成图文件名**跟着源文件走**（源文件是每次应用新生成的带时间戳文件）。
        //   原来固定叫 `comment_bg_fit.img`，换一条评论背景后路径不变、内容变了，
        //   Compose / 图片缓存按 URI 直接命中旧图 ⇒「换了素材评论区还是上一张」。
        val out = File(src.parentFile, "comment_bg_fit_" + src.nameWithoutExtension + ".img")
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
            // 清掉旧的合成图（每次应用源文件名都变，老的留着只会占空间）
            runCatching {
                src.parentFile?.listFiles()?.forEach { f ->
                    if (f.absolutePath != out.absolutePath && f.name.startsWith("comment_bg_fit")) {
                        f.delete()
                    }
                }
            }
            Logger.i(TAG, "comment_bg card composed " + outW + "x" + outH + " pattern=" + sw + "x" + sh)
            out
        }.getOrNull() ?: src
    }

    /** 在 MemberV2 → BiliComment$Member 转换完成后立刻改 userCardBg（官方时机）。 */
    private fun patchBuiltMember(member: Any?) {
        // ★★★ 2026-12-07 诊断：只记**自己**那条（原来的 probeN<40 上限会把自己的漏掉，
        //   因为评论列表里别人的评论远多于 40 条）。写文件绕开日志脱敏。
        runCatching {
            if (member != null) {
                val mid0 = runCatching {
                    member.javaClass.getField("mMid").get(member)?.toString()
                }.getOrNull()
                val self0 = selfMid()
                if (self0.isNotBlank() && mid0 == self0) {
                    val ctx0 = runCatching {
                        Class.forName("android.app.ActivityThread")
                            .getMethod("currentApplication").invoke(null) as? android.content.Context
                    }.getOrNull()
                    val d = ctx0?.getExternalFilesDir("probe")
                    if (d != null) {
                        val sailing0 = runCatching {
                            member.javaClass.getField("userSailing").get(member)
                        }.getOrNull()
                        val p0 = sailing0?.let {
                            runCatching { it.javaClass.getField("pendant").get(it) }.getOrNull()
                        }
                        val img0 = p0?.let {
                            runCatching { it.javaClass.getField("f16333image").get(it) as? String }
                                .getOrNull()
                        }
                        java.io.File(d, "self_cmt.txt").appendText(
                            "self hit mid=" + mid0 +
                                " sailing=" + (sailing0 != null) +
                                " pendant=" + (p0 != null) +
                                " img.len=" + (img0?.length ?: -1) + "\n",
                        )
                    }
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
            // ★★ 2026-12-07 **评论头像挂件**（用户：「评论还没改」）：
            //   评论列表是 Compose 渲染（`viewProbe` 只见到 ComposeView），
            //   protobuf 的 `getPendantImage` / `getGarbPendantImage` 零命中 ——
            //   说明渲染读的是**转换后的模型** `BiliComment$Member#userSailing`。
            //   `UserSailing` / `UserPendant` 都是 protobuf 生成类，只能用
            //   `toBuilder()/setPendant()/build()` 造新对象，再写回 `Member.userSailing`。
            runCatching { patchPendant(sailing) }
            runCatching {
                val fresh = pendingSailing ?: return@runCatching
                member.javaClass.getField("userSailing")
                    .also { it.isAccessible = true }
                    .set(member, fresh)
                pendingSailing = null
                if (pendantHits++ < 5) {
                    Logger.i(TAG, "comment_bg pendant -> written back to Member")
                }
            }
        }.onFailure { Logger.w(TAG, "patchBuiltMember failed " + it.javaClass.simpleName) }
    }

    /**
     * **从 protobuf 回包里认出「我自己那张评论卡片」的官方 URL**（2026-12-08）。
     *
     * ## 为什么必须在这一层
     *
     * 真机实证（`probe/comment_bg.txt` 只有 `self card urls +2`，再无其他）：
     * `viewmodel/l#e(BiliComment)` / `Member#getUserCardBg()` / `getFace()`
     * **全部零命中** —— 9.21 的评论区是 `comment3` 的 Compose 实现，
     * 直接用 protobuf `ReplyInfo` 渲染，根本不走 `comment2` 的 fastjson 模型。
     *
     * 而 `theme_json` 里的 `card_bg` 是**本机装扮配置**，跟服务端回包里的
     * `user_sailing.cardbg.image` 不是同一个地址（实测两个 hash 都对不上），
     * 所以只靠 theme_json 猜 URL 永远换不掉。
     *
     * ## 做法
     *
     * 钩 `MemberV2#getGarb()` 与 `#getUserSailing()`：
     * - 用 `getBasic().getMid()` 判身份，只认自己；
     * - 取出卡片官方 URL，**记进 [selfCardUrls]**；
     * - 真正换图交给图片层（`takeImageUrl`，和头像挂件同一条路，已验证可用）。
     *
     * 只记录、不改 protobuf —— 避免重建消息带来的兼容风险。
     */
    private fun installProtoCardRecorder(xp: XposedInterface, cl: ClassLoader): Boolean {
        val mv2 = runCatching {
            Class.forName("com.bapis.bilibili.main.community.reply.v1.MemberV2", false, cl)
        }.getOrNull() ?: return false
        var armed = 0

        fun midOf(target: Any?): String? = runCatching {
            if (target == null) return@runCatching null
            val basic = mv2.getMethod("getBasic").invoke(target) ?: return@runCatching null
            basic.javaClass.getMethod("getMid").invoke(basic)?.toString()
        }.getOrNull()

        // ① MemberV2#getGarb() → Garb.getCardImage()（评论卡片图）
        runCatching {
            val m = mv2.getMethod("getGarb")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#mv2garb"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val self = selfMid()
                        val mine = self.isNotBlank() && midOf(chain.thisObject) == self
                        if (protoProbe.incrementAndGet() <= 3) {
                            probe("comment_bg.txt", "mv2.getGarb mine=" + mine)
                        }
                        if (!mine || !LocalGarbAssets.isOn("comment_bg")) return@runCatching
                        val img = ret?.javaClass?.getMethod("getCardImage")
                            ?.invoke(ret) as? String
                        noteSelfCardUrl(img, "garb")
                        // ★ 直接替换 protobuf：返回一张卡片图已改成本地文件的副本。
                        val local = localCardUrl() ?: return@runCatching
                        val b = ret.javaClass.getMethod("toBuilder").invoke(ret)
                        b.javaClass.getMethod("setCardImage", String::class.java)
                            .invoke(b, local)
                        val rebuilt = b.javaClass.getMethod("build").invoke(b)
                        if (protoHits.incrementAndGet() <= 3) {
                            probe("comment_bg.txt", "garb replaced -> local")
                        }
                        @Suppress("UNCHECKED_CAST")
                        return@intercept rebuilt
                    }
                    ret
                }
            armed++
        }.onFailure { Logger.w(TAG, "proto recorder garb failed " + it.javaClass.simpleName) }

        // ② MemberV2#getUserSailing() → UserSailing.cardBg.image（新版卡片）
        runCatching {
            val m = mv2.getMethod("getUserSailing")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#mv2sailing"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val self = selfMid()
                        val mine = self.isNotBlank() && midOf(chain.thisObject) == self
                        if (sailProbe.incrementAndGet() <= 3) {
                            probe("comment_bg.txt", "mv2.getUserSailing mine=" + mine)
                        }
                        if (!mine || !LocalGarbAssets.isOn("comment_bg")) return@runCatching
                        val cardBg = ret?.javaClass?.getMethod("getCardBg")?.invoke(ret)
                        val img = cardBg?.javaClass?.getMethod("getImage")
                            ?.invoke(cardBg) as? String
                        noteSelfCardUrl(img, "sailing")
                        val local = localCardUrl() ?: return@runCatching
                        if (cardBg == null) return@runCatching
                        val cbB = cardBg.javaClass.getMethod("toBuilder").invoke(cardBg)
                        cbB.javaClass.getMethod("setImage", String::class.java).invoke(cbB, local)
                        val sB = ret.javaClass.getMethod("toBuilder").invoke(ret)
                        // ★ 反编译实证：`UserSailing.b#setCardBg` 收的是 **UserCardBG.b（builder）**，
                        //   不是已 build 的 message（见 UserSailing.java:301）。
                        sB.javaClass.getMethod("setCardBg", cbB.javaClass).invoke(sB, cbB)
                        val rebuilt = sB.javaClass.getMethod("build").invoke(sB)
                        if (protoHits.incrementAndGet() <= 3) {
                            probe("comment_bg.txt", "sailing replaced -> local")
                        }
                        @Suppress("UNCHECKED_CAST")
                        return@intercept rebuilt
                    }
                    ret
                }
            armed++
        }.onFailure { Logger.w(TAG, "proto recorder sailing failed " + it.javaClass.simpleName) }

        // ③ 皮肤编号：`UserFanShow#getNumDesc()`（宿主画 "NO." + 这里返回的文本）
        runCatching {
            val fanCls = Class.forName(
                "com.bapis.bilibili.vas.garb.model.UserFanShow", false, cl,
            )
            val numM = fanCls.getMethod("getNumDesc")
            xp.hook(numM)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#numdesc"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val n0 = numProbe.incrementAndGet()
                        if (n0 <= 5) {
                            probe(
                                "comment_bg.txt",
                                "numDesc called #" + n0 + " badge=" + Prefs.bool(K_BADGE) +
                                    " win=" + selfWindowOpen() + " raw=" + ret,
                            )
                        }
                        if (!Prefs.bool(K_BADGE)) return@runCatching
                        if (!selfWindowOpen()) return@runCatching
                        val n = number()
                        if (n.isBlank()) return@runCatching
                        if (n0 <= 5) probe("comment_bg.txt", "badge numDesc -> " + n)
                        @Suppress("UNCHECKED_CAST")
                        return@intercept n
                    }
                    ret
                }
            armed++
        }.onFailure { Logger.w(TAG, "proto badge hook failed " + it.javaClass.simpleName) }

        // ④ ★ 2026-12-08 **自适应学习真实卡号**（换手机 / 换账号自动适配，不写死）。
        //   反编译实证（`kntr/common/comment/card/parser/comment/a.java`）：
        //   评论解析器对每条评论都调 **`KReplyInfo#getMemberV2()`**（Kotlin 包装类，
        //   不是 protobuf 的 `ReplyInfo`）—— 钩错类会零命中，这是上一版的坑。
        //   `KReplyInfo#getMid()` 是作者 mid、
        //   `KMemberV2#getGarb().getCardNumber()` 是**服务端下发的真实卡号**。
        //   解析发生在渲染之前 ⇒ 第一次进评论区就能学到，随后的 `b880.a` 精确命中。
        runCatching {
            val kriCls = Class.forName(
                "com.bapis.bilibili.main.community.reply.v1.KReplyInfo", false, cl,
            )
            val m = kriCls.getMethod("getMemberV2")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#learn"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val self = selfMid()
                        if (self.isBlank()) return@runCatching
                        val kri = chain.getThisObject() ?: return@runCatching
                        val mid = runCatching {
                            kri.javaClass.getMethod("getMid").invoke(kri)?.toString()
                        }.getOrNull() ?: return@runCatching
                        if (mid != self) return@runCatching
                        val mv2 = ret ?: return@runCatching
                        val garb = runCatching {
                            mv2.javaClass.getMethod("getGarb").invoke(mv2)
                        }.getOrNull() ?: return@runCatching
                        val num = runCatching {
                            garb.javaClass.getMethod("getCardNumber").invoke(garb) as? String
                        }.getOrNull()
                        if (num.isNullOrBlank()) return@runCatching
                        val learned = stripNo(num)
                        val cur = Prefs.string(K_CARD_NUMBER).trim()
                        if (stripNo(cur) != learned) {
                            Prefs.putLocal(K_CARD_NUMBER, learned)
                            probe("comment_bg.txt", "learned card number=" + learned + " (was=" + cur + ")")
                        }
                    }
                    ret
                }
            armed++
            Logger.i(TAG, "comment_bg learn hook armed (KReplyInfo#getMemberV2)")
        }.onFailure { Logger.w(TAG, "comment_bg learn hook failed " + it.javaClass.simpleName) }

        Logger.i(TAG, "comment_bg proto recorder armed=" + armed)
        return armed > 0
    }

    private val numProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 本地卡片图的 URL。
     *
     * ★★★ 2026-12-08 **「只剩编号、图没了」的根因**：
     *   这里原来返回 `file://…`，而 `ImmutableImageRequest#isNet()` 是**构造期**按原始
     *   http 地址算好的（`takeImageUrl` 只是返回值，改不了这个判定）⇒ 加载器仍然走
     *   **网络分支**去请求一个 `file://` 地址 ⇒ 必然失败 ⇒ 图片空白，只剩宿主自己画的编号。
     *
     *   头像挂件之所以一直好用，正是因为它换的是**另一个 http 地址**（CDN 上的挂件图）。
     *
     * 所以这里改成：**优先返回该素材的官方 CDN 地址**（装扮库素材本来就有，
     * 972×162 官方版式，编号由宿主画在上面）；只有本地自选图片才退回本地文件服务。
     */
    private fun localCardUrl(): String? {
        // ★★★ 2026-12-08 **实测结论：只有 http 地址能真正显示**。
        //   - 返回 `file://` → 探针显示 `isNet -> false` 且加载器走了本地分支，
        //     但界面依旧显示原图（Compose 的 painter 按 URL 记忆，本地分支的失败被吞掉）；
        //   - 返回 **官方 CDN 地址**（http）→ 界面确实变了（用户实测「有了」）。
        //
        //   所以这里优先给「该素材自己的官方 CDN 地址」——
        //   装扮库素材本来就有，972×162 官方版式，编号由宿主画在上面。
        for (cat in listOf("comment_bg", "card_bg")) {
            val src = GarbImageKeys.normalize(LocalGarbAssets.debugSrc(cat))
            if (src.startsWith("http")) {
                if (localProbe.incrementAndGet() <= 6) {
                    probe("comment_bg.txt", "local card -> cdn src " + src.substringAfterLast('/').take(12))
                }
                return src
            }
        }
        // 本地自选图片（没有 CDN 地址）才退回 file://
        val f = commentCard()
            ?: LocalGarbAssets.ensureLocalFile("comment_bg")
            ?: LocalGarbAssets.ensureLocalFile("card_bg")
            ?: return null
        if (localProbe.incrementAndGet() <= 8) {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath, o) }
            probe(
                "comment_bg.txt",
                "local card file=" + f.name + " size=" + f.length() +
                    " decoded=" + o.outWidth + "x" + o.outHeight,
            )
        }
        runCatching {
            val d = Prefs.appContext?.getExternalFilesDir("probe") ?: return@runCatching
            val out = java.io.File(d, "card_preview.png")
            if (!out.exists() || out.length() != f.length()) f.copyTo(out, overwrite = true)
        }
        return "file://" + f.absolutePath
    }

    /**
     * 让 `isNet()` 对 `file://` 返回 false —— 加载器才会走本地分支读字节。
     *
     * 不这么做的话，`takeImageUrl` 返回 `file://` 会被当成网络地址请求，必然失败
     * （探针实证：本地 HTTP 服务一次请求都没收到）。
     */
    private fun installIsNetHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName("kntr.base.imageloader.ImmutableImageRequest", false, cl)
        val m = cls.getMethod("isNet")
        val takeM = cls.getMethod("takeImageUrl")
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#isnet"))
            .intercept { chain ->
                val ret = chain.proceed()
                val url = runCatching { takeM.invoke(chain.thisObject) as? String }.getOrNull()
                if (url != null && url.startsWith("file://")) {
                    if (isNetProbe.incrementAndGet() <= 3) {
                        probe("comment_bg.txt", "isNet -> false (local file)")
                    }
                    return@intercept false
                }
                ret
            }
        Logger.i(TAG, "comment_bg isNet hook armed")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg isNet hook failed " + it.javaClass.simpleName)
        false
    }

    /**
     * **评论数据转换入口**（2026-12-08 定案）。
     *
     * 反编译实证（`defpackage/kt50.java:767`）：
     * ```java
     * public static final CommentItem.f C(MemberV2 memberV2, long j,
     *                                     ReplyControl replyControl, SubjectControl subjectControl) {
     *     ...
     *     } else if (memberV2.hasUserSailing()) {
     *         UserCardBG cardBg = memberV2.getUserSailing().getCardBg();
     *         String image2 = cardBg.getImage();          // ← 卡面图
     * ```
     *
     * 这是 **protobuf → Compose 模型**的唯一转换点，每条评论必过。
     * 在这里把 `MemberV2.userSailing.cardBg.image` 换成本地图，
     * 下游拿到的就是我们的图 —— 不依赖图片层、不依赖 URL 学习、不会误伤别人。
     */
    private fun installConverterHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        // ★ jadx 的 `defpackage` 是**默认包**的伪包名，运行时类名就是 `kt50`。
        val cls = Class.forName("kt50", false, cl)
        // ★★★ 2026-12-08：**主评论列表走的是 `kt50.B(ReplyInfo, …)`**，
        //   而不是 `kt50.C(MemberV2, …)` —— 后者被 R8 内联进了 `B`，
        //   所以挂 `C` 一次都不命中（真机 `conv.C` 探针为空就是这么回事）。
        //   挂 `B` 才是真正每条评论必过的入口。
        val m = cls.declaredMethods.firstOrNull {
            it.name == "B" && it.parameterCount == 5 &&
                it.parameterTypes[0].name == "com.bapis.bilibili.main.community.reply.v1.ReplyInfo"
        } ?: return false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#convB"))
            .intercept { chain ->
                val patched = runCatching {
                    val replyInfo = chain.getArg(0) ?: return@runCatching null
                    val memberV2 = replyInfo.javaClass.getMethod("getMemberV2").invoke(replyInfo)
                        ?: return@runCatching null
                    val basic = memberV2.javaClass.getMethod("getBasic").invoke(memberV2)
                        ?: return@runCatching null
                    val mid = basic.javaClass.getMethod("getMid").invoke(basic)?.toString()
                        ?: return@runCatching null
                    val self = selfMid()
                    val hasSailing = memberV2.javaClass.getMethod("hasUserSailing")
                        .invoke(memberV2) as? Boolean ?: false
                    if (convProbe.incrementAndGet() <= 8) {
                        probe(
                            "comment_bg.txt",
                            "conv.B mid=" + mid + " self=" + self + " sailing=" + hasSailing,
                        )
                    }
                    if (!LocalGarbAssets.isOn("comment_bg")) return@runCatching null
                    if (self.isBlank() || mid != self) return@runCatching null
                    if (!hasSailing) return@runCatching null
                    val local = localCardUrl() ?: return@runCatching null
                    val sailing = memberV2.javaClass.getMethod("getUserSailing").invoke(memberV2)
                        ?: return@runCatching null
                    val cardBg = sailing.javaClass.getMethod("getCardBg").invoke(sailing)
                        ?: return@runCatching null
                    // UserCardBG.b.setImage(String)
                    val cbB = cardBg.javaClass.getMethod("toBuilder").invoke(cardBg)
                    cbB.javaClass.getMethod("setImage", String::class.java).invoke(cbB, local)
                    // UserSailing.b.setCardBg(UserCardBG.b)
                    val sB = sailing.javaClass.getMethod("toBuilder").invoke(sailing)
                    sB.javaClass.getMethod("setCardBg", cbB.javaClass).invoke(sB, cbB)
                    // MemberV2.c.setUserSailing(UserSailing.b)
                    val mB = memberV2.javaClass.getMethod("toBuilder").invoke(memberV2)
                    mB.javaClass.getMethod("setUserSailing", sB.javaClass).invoke(mB, sB)
                    // ReplyInfo.b.setMemberV2(MemberV2.c)
                    val rB = replyInfo.javaClass.getMethod("toBuilder").invoke(replyInfo)
                    rB.javaClass.getMethod("setMemberV2", mB.javaClass).invoke(rB, mB)
                    val rebuilt = rB.javaClass.getMethod("build").invoke(rB)
                    if (convHits.incrementAndGet() <= 5) {
                        probe("comment_bg.txt", "converter patch mid=" + mid + " -> local")
                    }
                    rebuilt
                }.getOrNull() ?: return@intercept chain.proceed()
                val rest = chain.getArgs().drop(1)
                chain.proceed(arrayOf(patched, *rest.toTypedArray()))
            }
        HookRegistry.register(
            F, SITE, SIG + "#convB", true, true, "armed on kt50.B(ReplyInfo,…)",
        )
        Logger.i(TAG, "comment_bg converter hook armed (B)")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg converter hook failed " + it.javaClass.simpleName)
        false
    }

    private val convHits = java.util.concurrent.atomic.AtomicInteger(0)

    /** 转换入口调用计数（诊断）。 */
    private val convProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * **卡面数据反序列化入口**（2026-12-08 最终定案）。
     *
     * 反编译 + DEX 调用图实证：
     * - 主评论列表的卡面数据**不走** `kt50.C`（`CommentItem` 那条路），
     *   而是走 `com.bili.digital.common.component.DigitalDecorationData`；
     * - `DigitalDecorationData` 由 `DigitalDecorationData_JsonDescriptor#constructWith(Object[])` 构造，
     *   参数顺序 = `[jump_url, fan, image, image_group]`；
     * - `fan` 是 `com.bili.digital.common.component.Fan`，字段 `e` = `numDesc`（编号数字）。
     *
     * 所以：**编号就是身份**。只有自己的卡片才带自己的编号，
     * 别人的编号不同 ⇒ 绝不会误伤。这里在构造前把 `image` 换成本地图即可。
     */
    private fun installDecorationHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(
            "com.bili.digital.common.component.DigitalDecorationData_JsonDescriptor", false, cl,
        )
        val m = cls.getMethod("constructWith", Array<Any>::class.java)
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#dec"))
            .intercept { chain ->
                val args = chain.getArg(0) as? Array<Any?>
                if (args != null && args.size >= 4 && LocalGarbAssets.isOn("comment_bg")) {
                    val patched = runCatching {
                        val fan = args[1] ?: return@runCatching false
                        val num = fan.javaClass.getField("e").get(fan) as? String
                        // ★ 2026-12-08：用**自适应学到的真实卡号**（不是空间头图的随机占位）
                        val mine = cardNumber()
                        if (decProbe.incrementAndGet() <= 8) {
                            probe("comment_bg.txt", "dec num=" + num + " mine=" + mine)
                        }
                        if (num.isNullOrBlank() || mine.isBlank() || num != mine) {
                            return@runCatching false
                        }
                        val local = localCardUrl() ?: return@runCatching false
                        args[2] = local
                        probe("comment_bg.txt", "decoration patch num=" + num + " -> local")
                        true
                    }.getOrDefault(false)
                    if (patched) return@intercept chain.proceed(arrayOf(args))
                }
                chain.proceed()
            }
        HookRegistry.register(
            F, SITE, SIG + "#dec", true, true,
            "armed on DigitalDecorationData_JsonDescriptor#constructWith",
        )
        Logger.i(TAG, "comment_bg decoration hook armed")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg decoration hook failed " + it.javaClass.simpleName)
        false
    }

    /**
     * **评论区数字装扮卡的真实映射入口**（2026-12-08 定案，主评论列表）。
     *
     * 反编译实证（`defpackage/b880.java:11`）：
     * ```java
     * public static final c a(CommentUserInfoRendererModel.e eVar) {
     *     CommentUserInfoRendererModel.g gVar = eVar.d;      // 卡面信息
     *     String str3 = eVar.a;                              // 卡面图 URL
     *     ...
     *     strB = kqg1.b(gVar.d, "\n", gVar.b);               // 编号文本（前缀 + 数字）
     *     return new c(new u780(str4, strB, str, ycoVar, ...));
     * }
     * ```
     *
     * 所以：**`eVar.a` 是卡面图，`eVar.d.b` 是编号**。
     * 按编号匹配（账号 + 装扮唯一）→ 只改自己那张，绝不动别人。
     */
    private fun installCardMapperHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName("b880", false, cl)
        val m = cls.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterCount == 1 &&
                it.parameterTypes[0].name ==
                "kntr.common.comment.card.model.comment.CommentUserInfoRendererModel\$e"
        } ?: return false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#cardmap"))
            .intercept { chain ->
                runCatching {
                    if (!LocalGarbAssets.isOn("comment_bg")) return@runCatching
                    val eVar = chain.getArg(0) ?: return@runCatching
                    val g = eVar.javaClass.getField("d").get(eVar)
                    val num = g?.javaClass?.getField("b")?.get(g) as? String
                    val mine = cardNumber()
                    val img = runCatching {
                        eVar.javaClass.getField("a").get(eVar) as? String
                    }.getOrNull()
                    val hash = img?.substringBefore('?')?.substringBefore('@')
                        ?.substringAfterLast('/')?.take(10)
                    // ★ 2026-12-08 **学习必须每次都记**（原来被包在探针计数里，
                    //   超过 20 条后就不再记录 ⇒ 自己的卡排在后面时永远学不到）。
                    if (!num.isNullOrBlank() && !hash.isNullOrBlank()) {
                        cardNumByHash[hash] = num
                    }
                    if (mapProbe.incrementAndGet() <= 20) {
                        probe(
                            "comment_bg.txt",
                            "cardmap num=" + num + " mine=" + mine + " img=" + hash,
                        )
                    }
                    if (num.isNullOrBlank() || mine.isBlank()) return@runCatching
                    if (stripNo(num) != mine) return@runCatching
                    val local = localCardUrl() ?: return@runCatching
                    val f = eVar.javaClass.getField("a")
                    f.isAccessible = true
                    f.set(eVar, local)
                    // ★ 2026-12-08 **imageGroup 覆盖主图**：
                    //   `b880.a` 里 `eVar.e != null && eVar.e.a == 1` 时用的是
                    //   `eVar.e.b`（动图首帧），只改 `eVar.a` 等于没改。
                    //   这里把 imageGroup 置 null，让它回落到已替换的 `eVar.a`。
                    runCatching {
                        val j = eVar.javaClass.getField("e").get(eVar)
                        if (j != null) {
                            val ja = j.javaClass.getField("a").getInt(j)
                            if (ja == 1) {
                                val jf = eVar.javaClass.getField("e")
                                jf.isAccessible = true
                                jf.set(eVar, null)
                                probe("comment_bg.txt", "CARD MAP null imageGroup num=" + num)
                            }
                        }
                    }
                    // ★ 2026-12-08 **编号也要一起换**：
                    //   图是 `eVar.a`，编号是 `eVar.d.b`（服务端下发的真实卡号 101139）。
                    //   用户设置的是「空间头图编号」⇒ 这里把它覆盖成 `number()`，
                    //   否则卡面换了、编号还是服务端那个。
                    runCatching {
                        val gField = eVar.javaClass.getField("d")
                        gField.isAccessible = true
                        val gObj = gField.get(eVar)
                        if (gObj != null) {
                            val bf = gObj.javaClass.getField("b")
                            bf.isAccessible = true
                            val want = number()
                            if (!want.isBlank() && bf.get(gObj) != want) {
                                bf.set(gObj, want)
                                probe("comment_bg.txt", "CARD MAP set num=" + want)
                            }
                        }
                    }
                    probe("comment_bg.txt", "CARD MAP patch num=" + num + " -> local")
                }
                chain.proceed()
            }
        HookRegistry.register(
            F, SITE, SIG + "#cardmap", true, true,
            "armed on b880.a(CommentUserInfoRendererModel\$e)",
        )
        Logger.i(TAG, "comment_bg card mapper hook armed")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg card mapper hook failed " + it.javaClass.simpleName)
        false
    }

    private val mapProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 卡图 hash → 编号（自动学习用）。 */
    private val cardNumByHash = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 最近一次卡图 hash（用来和头像配对）。 */
    @Volatile
    private var lastCardHash: String? = null

    private val decProbe = java.util.concurrent.atomic.AtomicInteger(0)

    private val isNetProbe = java.util.concurrent.atomic.AtomicInteger(0)

    private val localProbe = java.util.concurrent.atomic.AtomicInteger(0)

    private val protoHits = java.util.concurrent.atomic.AtomicInteger(0)

    /** Compose 图片层卡片栈采样计数（2026-12-08 诊断）。 */
    private val composeStackN = java.util.concurrent.atomic.AtomicInteger(0)

    private val protoProbe = java.util.concurrent.atomic.AtomicInteger(0)
    private val sailProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 记一条「自己的卡面官方 URL」（去掉 `@缩放` / `?参数`，图片层按基址匹配）。 */
    private fun noteSelfCardUrl(url: String?, from: String) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        val base = GarbImageKeys.normalize(url).substringBefore('?').substringBefore('@')
        if (base.isBlank()) return
        if (selfCardUrls.add(base)) {
            probe("comment_bg.txt", "self card url(" + from + "): " + base.substringAfterLast('/').take(12))
            // ★ 2026-12-08：**持久化**。评论区那张小卡往往在「认出我的头像」之前
            //   就已经请求过一次，本次换不掉；存下来后，下次进评论区/切 tab 重排就能命中。
            runCatching {
                val set = Prefs.string(K_SELF_CARDS).split('\n')
                    .filter { it.isNotBlank() }.toMutableSet()
                set.add(base)
                Prefs.putLocal(K_SELF_CARDS, set.toList().takeLast(24).joinToString("\n"))
            }
        }
    }

    /** 从本地恢复上次学到的「我的卡面 URL」。 */
    private fun restoreSelfCardUrls() {
        if (restored) return
        restored = true
        // ★★★ 2026-12-08 **旧数据全部作废**（v3）。
        //   之前的版本用 URL 学习 + 对称窗口，学到的是**别人**的卡（`4600b06962bc`），
        //   导致 `isSelfCardUrl` 匹配后把别人那条也换了 ⇒ 「很多都变成一样的」。
        //   现在只认「头像之后第一张」这个身份信号，不靠 URL 匹配任何人。
        runCatching {
            val ver = Prefs.string(K_SELF_CARDS_VER)
            if (ver != "3") {
                Prefs.putLocal(K_SELF_CARDS, "")
                Prefs.putLocal(K_SELF_CARDS_VER, "3")
                selfCardUrls.clear()
            }
        }
    }

    private var restored = false

    private const val K_SELF_CARDS = "roam.comment_bg.self_cards"
    private const val K_SELF_CARDS_VER = "roam.comment_bg.self_cards_ver"

    /** 一次性诊断：把所有 garb 图都换成本地图（已验证通过，保持关闭）。 */
    private const val DEBUG_SWAP_ALL = false

    /**
     * **评论卡片绑定入口**（2026-12-08）。
     *
     * 反编译实证（9.21.0，`_scratch/host921-search/.../comments/viewmodel/l.java:678`）：
     * ```java
     * public final void e(BiliComment biliComment) {
     *     ...
     *     UserCardBg userCardBg = member.getUserCardBg();
     *     if (member.userSailing != null && userCardBg != null) {
     *         mVar.l.set(userCardBg.f16332image);          // ← 卡面图
     *         if (userCardBg.fan.isFans()) mVar.n.set("NO.\n" + userCardBg.fan.numDesc);
     * ```
     * 这是 9.21 里**唯一**读取 `userCardBg` 并把图/编号写进 data-binding 的地方。
     * 在 `proceed()` **之前**改模型，绑定读到的就是本地图与我们的编号。
     *
     * 为什么不再依赖 `getFace()`：真机日志里 `probe/getface.txt` 从未生成，
     * 说明 9.21 的 Compose 评论根本不调这个 getter。
     */
    private fun installBinderHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(
            "com.bilibili.app.comm.comment2.comments.viewmodel.l", false, cl,
        )
        val m = cls.declaredMethods.firstOrNull {
            it.name == "e" && it.parameterCount == 1 &&
                it.parameterTypes[0].name == "com.bilibili.app.comm.comment2.model.BiliComment"
        } ?: return false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#bind9"))
            .intercept { chain ->
                val n = bindHits.incrementAndGet()
                if (n <= 3) probe("comment_bg.txt", "binder hit #" + n)
                val c = chain.getArg(0)
                if (c != null) {
                    runCatching { applySelfCardBg(c) }
                        .onFailure { Logger.w(TAG, "binder apply failed " + it.javaClass.simpleName) }
                }
                chain.proceed()
            }
        HookRegistry.register(
            F, SITE, SIG + "#bind9", true, true,
            "armed on comments/viewmodel/l#e(BiliComment)",
        )
        Logger.i(TAG, "comment_bg binder armed (" + m.name + ")")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg binder failed " + it.javaClass.simpleName)
        false
    }

    /** 绑定入口命中次数（诊断）。 */
    private val bindHits = java.util.concurrent.atomic.AtomicInteger(0)

    /** `getUserCardBg()` 调到的次数（诊断）。 */
    private val getterHits = java.util.concurrent.atomic.AtomicInteger(0)

    /** Compose 图片层命中次数（诊断）。 */
    private val composeHits = java.util.concurrent.atomic.AtomicInteger(0)

    /** 上次刷新「自己的卡面官方 URL」的时间。 */
    @Volatile
    private var lastUrlRefresh = 0L

    /**
     * **把自己「官方卡面 URL」补进 [selfCardUrls]**（2026-12-08）。
     *
     * 思路与头像挂件一致：评论区的图是 Compose 加载的，只要知道"自己那张卡的官方地址"，
     * 就能在图片层精确替换。挂件是从空间页 H5 的 `PENDENT_LAYER` 记下来的；
     * 卡面没有对应图层，改从**宿主当前装扮**里取：
     * `theme_json.user_equip.suit_items.card_bg[*].properties.image`（972×162 原图）。
     *
     * 只收 `card_bg`（评论背景），绝不收 `card`（动态卡片）—— 否则会误伤别人的卡。
     */
    private fun refreshSelfCardUrls() {
        val now = System.currentTimeMillis()
        if (now - lastUrlRefresh < 5000L) return
        lastUrlRefresh = now
        runCatching {
            val roots = ArrayList<org.json.JSONObject>(2)
            // ① theme_json（宿主分部件读的那份）
            runCatching {
                org.json.JSONObject(Prefs.string(Prefs.K_ROAM_THEME_JSON))
                    .optJSONObject("user_equip")?.let { roots.add(it) }
            }
            // ② theme_garb（模块自己写的那份，结构与 ① 同层）
            runCatching { roots.add(org.json.JSONObject(Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB))) }
            var added = 0
            for (root in roots) {
                val suit = root.optJSONObject("suit_items") ?: continue
                val arr = suit.optJSONArray("card_bg") ?: continue
                for (i in 0 until arr.length()) {
                    val props = arr.optJSONObject(i)?.optJSONObject("properties") ?: continue
                    for (k in listOf("image", "image_preview_small")) {
                        val v = GarbImageKeys.normalize(props.optString(k))
                        if (!v.startsWith("http")) continue
                        val base = v.substringBefore('?').substringBefore('@')
                        if (selfCardUrls.add(base)) {
                            added++
                            // 只记 hash 段，便于和设备上抓到的 URL 对照（不落完整地址）。
                            probe("comment_bg.txt", "self card url: " + base.substringAfterLast('/').take(12))
                        }
                    }
                }
            }
            if (added > 0) probe("comment_bg.txt", "self card urls +" + added + " total=" + selfCardUrls.size)
        }
    }

    /**
     * **Compose 图片层替换**（2026-12-08，与头像挂件同一套）。
     *
     * 钩 `kntr.base.imageloader.ImmutableImageRequest#takeImageUrl()`：
     * 返回值命中"自己那张卡的官方地址"时换成本地合成图。
     * 这是评论区真正走的那条图路（`garburls.txt` 里 `@1080w_146h` 就是卡面尺寸）。
     */
    private fun installComposeImageHook(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName("kntr.base.imageloader.ImmutableImageRequest", false, cl)
        val m = cls.getMethod("takeImageUrl")
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG + "#takeurl"))
            .intercept { chain ->
                val ret = chain.proceed() as? String ?: return@intercept null
                // ★★★ 2026-12-08 **必须放在 /bfs/garb/ 过滤之前**：
                //   头像地址是 `/bfs/face/…`，之前被那句过滤直接 return 掉，
                //   于是「看到自己头像 → 打开窗口」这一步从来没执行过
                //   （探针里 `self face seen` 一次都没出现就是这个原因）。
                SelfFace.refreshForAccount()
                SelfFace.restore()
                restoreSelfCardUrls()
                val nowMs = System.currentTimeMillis()
                if (SelfFace.isMine(ret)) {
                    selfFaceSignalAt = nowMs
                    selfNextCardArmed = true
                    if (seqProbe.incrementAndGet() <= 80) {
                        probe("comment_bg.txt", "SEQ FACE-MINE")
                    }
                    return@intercept ret
                }
                if (SelfFace.isFaceUrl(ret)) {
                    if (seqProbe.incrementAndGet() <= 80) {
                        probe("comment_bg.txt", "SEQ FACE " + ret.substringAfterLast('/').take(10))
                    }
                    return@intercept ret
                }
                if (!ret.contains("/bfs/garb/")) return@intercept ret
                // ★ 2026-12-08：**卡面不一定是 `1080w_146h`**（那是大图变体）。
                //   评论区右上角那张小卡可能是别的尺寸后缀，所以改成
                //   「garb 图 且 不是头像挂件层」都算候选，并把后缀记下来核对。
                val isPendant = ret.contains("widget-layer-avatar")
                val isCardCandidate = !isPendant
                if (isCardCandidate) {
                    val suffix = ret.substringAfter('@', "(none)")
                    if (cardSuffixSeen.add(suffix) && cardSuffixSeen.size <= 20) {
                        probe("comment_bg.txt", "garb suffix: " + suffix)
                    }
                    // ★ 2026-12-08：记下最近一次卡图 hash（与头像配对学习卡号用）。
                    lastCardHash = ret.substringBefore('?').substringBefore('@')
                        .substringAfterLast('/').take(10)
                    if (seqProbe.incrementAndGet() <= 80) {
                        val small = ret.contains("@1e_1c_85q.avif") && !ret.contains("@1080w")
                        probe(
                            "comment_bg.txt",
                            "SEQ CARD " + (if (small) "SMALL " else "BIG   ") + lastCardHash,
                        )
                    }
                }
                // ★★★ 2026-12-08 诊断：卡片尺寸（1080×146）的图到底由谁发起加载。
                //   模型层全部零命中，必须靠调用栈定位真实数据源。
                if (ret.contains("1080w_146h") && composeStackN.incrementAndGet() <= 8) {
                    runCatching {
                        val d = Prefs.appContext?.getExternalFilesDir("probe")
                        if (d != null) {
                            val sb = StringBuilder()
                            sb.append("== ").append(ret.substringAfterLast('/')).append('\n')
                            for (e in Thread.currentThread().stackTrace.drop(2).take(20)) {
                                val cn = e.className
                                if (cn.startsWith("java.") || cn.startsWith("android.os.") ||
                                    cn.startsWith("kotlin.") || cn.startsWith("com.opensource")
                                ) continue
                                sb.append("   ").append(cn).append('.').append(e.methodName).append('\n')
                            }
                            java.io.File(d, "cardstack.txt").appendText(sb.toString())
                        }
                    }
                }
                if (!LocalGarbAssets.isOn("comment_bg")) return@intercept ret
                // ★★★ 2026-12-08 **一次性诊断开关**：把所有非挂件的 garb 图都换成本地图。
                //   目的：确认「评论区右上角那张卡」到底有没有走 takeImageUrl。
                //   验证完立刻改回 false（会误伤别人，只用于定位）。
                if (DEBUG_SWAP_ALL && !ret.contains("widget-layer-avatar")) {
                    val local = localCardUrl()
                    if (local != null) {
                        if (composeHits.incrementAndGet() <= 20) {
                            probe(
                                "comment_bg.txt",
                                "DEBUG swap-all from=" + ret.substringAfterLast('/').take(12) +
                                    " @" + ret.substringAfter('@', "(none)"),
                            )
                        }
                        return@intercept local
                    }
                }
                // ★★★ 2026-12-08 **已验证：小卡确实走 takeImageUrl**（DEBUG_SWAP_ALL 全换成功）。
                //   身份判定分两条：
                //   1) **主路径：按卡号精确匹配** —— cardmap 在数据层记录了 `hash → 编号`，
                //      这里查映射，编号 == 自己的卡号才换 ⇒ 绝不误伤别人。
                //   2) 兜底：映射还没建立时，用「看到自己头像 → 之后第一张小卡」——
                //      探针实证这个兜底会误伤（头像后第一张可能是别人的卡），
                //      所以只在 `cardNumByHash` 为空时启用。
                if (ret.contains("/bfs/garb/") && !ret.contains("widget-layer-avatar")) {
                    // ---- 主路径：卡号精确匹配 ----
                    if (ret.contains("@1e_1c_85q.avif") && !ret.contains("@1080w_146h")) {
                        val hash = ret.substringBefore('?').substringBefore('@')
                            .substringAfterLast('/').take(10)
                        val learnedNum = cardNumByHash[hash]
                        val mine = cardNumber()
                        if (!learnedNum.isNullOrBlank() && mine.isNotBlank() &&
                            stripNo(learnedNum) == mine
                        ) {
                            val local = localCardUrl()
                            if (local != null) {
                                if (composeHits.incrementAndGet() <= 3) {
                                    probe(
                                        "comment_bg.txt",
                                        "compose swap -> local (num=" + learnedNum +
                                            ") from=" + hash,
                                    )
                                }
                                return@intercept local
                            }
                        }
                    }
                    // ---- 兜底：头像信号（仅在映射未建立时） ----
                    if (selfNextCardArmed && cardNumByHash.isEmpty()) {
                        if (ret.contains("@1e_1c_85q.avif") && !ret.contains("@1080w_146h")) {
                            selfNextCardArmed = false
                            val local = localCardUrl()
                            if (local != null) {
                                if (composeHits.incrementAndGet() <= 3) {
                                    probe(
                                        "comment_bg.txt",
                                        "compose swap -> local (fallback) from=" +
                                            ret.substringAfterLast('/').take(12),
                                    )
                                }
                                return@intercept local
                            }
                        }
                    }
                }
                return@intercept ret
            }
        Logger.i(TAG, "comment_bg compose image hook armed")
        true
    }.getOrElse {
        Logger.w(TAG, "comment_bg compose image hook failed " + it.javaClass.simpleName)
        false
    }

    /** 已经处理过的挂件信号（保证一次合成只换一张卡）。 */
    @Volatile
    private var lastSwapSignal = 0L

    /** 「正在合成我这条评论」的窗口（看到自己头像后 1.2 秒内）。 */
    fun selfWindowOpen(): Boolean {
        val sig = selfFaceSignalAt
        return sig != 0L && System.currentTimeMillis() - sig <= 1200L
    }

    /** 看到自己头像后，「下一张卡图」是否待换。 */
    @Volatile
    private var selfNextCardArmed = false

    /** 看到自己头像的时间戳（身份信号，账号唯一）。 */
    @Volatile
    private var selfFaceSignalAt = 0L

    private val faceProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 顺序采样计数（诊断：卡图与头像的先后关系）。 */
    private val seqProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 看到「别人的头像」的采样计数（诊断）。 */
    private val faceMissProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 最近见到的卡图 URL 与时间戳（对称学习用）。 */
    private val recentCards = ArrayList<Pair<String, Long>>()

    /** 见过的 garb 图后缀（诊断：确认评论区那张小卡用的是哪个尺寸变体）。 */
    private val cardSuffixSeen = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** 通过身份判定、真正进入替换的次数（诊断）。 */
    private val applyLog = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 诊断落盘：日志通道在本进程里常被脱敏 / 去重，排查一律写文件
     * （`/sdcard/Android/data/tv.danmaku.bili/files/probe/`，adb 可直接 pull）。
     */
    private fun probe(name: String, line: String) {
        runCatching {
            val d = Prefs.appContext?.getExternalFilesDir("probe") ?: return@runCatching
            java.io.File(d, name).appendText(line + "\n")
        }
    }

    /**
     * **评论头像挂件（2026-12-07 定案）**：钩 `BiliComment#getPendant()`。
     *
     * 反编译实证（9.21，`_scratch/host921-search/.../model/BiliComment.java:397`）：
     * ```java
     * public UserPendant getPendant() {
     *     Member member = this.mMember;
     *     if (member == null || (userSailing = member.userSailing) == null) return null;
     *     return userSailing.pendant;
     * }
     * ```
     * 这是 Compose 渲染读挂件的**唯一入口**（`UserPendant` 是 Parcelable，
     * 字段 `f16333image` 是普通 public String，可直接写）。
     *
     * 为什么不钩转换函数：9.21 的 `CommentRpcKt` 已不存在（反编译目录里搜不到），
     * 所以 `patchBuiltMember` 那条链路 `protobuf Member not found`，从未生效。
     *
     * 只改自己的评论：`chain.thisObject` 是 `BiliComment`，读 `mMember.mMid` 比对。
     */
    private fun installCommentPendantGetter(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.comm.comment2.model.BiliComment", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "comment_bg pendant: BiliComment not found")
            return
        }
        val m = runCatching { cls.getMethod("getFace") }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "comment_bg pendant: getFace() not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#faceget"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    pendGetProbe += 1
                    if (pendGetProbe <= 20) {
                        // ★ 2026-12-07：Log 通道在本进程里不可靠（多次零输出），
                        //   诊断一律落文件。
                        runCatching {
                            val d = com.bilipnp.app.core.config.Prefs.appContext
                                ?.getExternalFilesDir("probe") ?: return@runCatching
                            java.io.File(d, "getface.txt").appendText("hit " + pendGetProbe + "\n")
                        }
                    }
                    // ★★ 2026-12-07 用户：「评论背景页的启用评论背景、启用皮肤编号实现」——
                    //   **根因**：这两个开关原本只挂在 `getUserCardBg()` / `CommentRpcKt.k()`
                    //   上，而 9.21 评论区是 **Compose 渲染**，那两条入口命中 0 次
                    //   （见 docs/2026-12-07_评论区头像挂件排查.md）。
                    //   `getFace()` 是每条评论必调的唯一切口，背景 / 编号 / 挂件都在这里做。
                    //   ⚠ 不能再像原来那样「挂件没开就整条 return」——那会把背景一起挡掉。
                    val comment = chain.thisObject ?: return@intercept ret
                    val self = selfMid()
                    if (self.isBlank()) return@intercept ret
                    val mid = runCatching {
                        val member = comment.javaClass.getField("mMember")
                            .also { it.isAccessible = true }.get(comment)
                        member?.javaClass?.getField("mMid")
                            ?.also { it.isAccessible = true }?.get(member)?.toString()
                    }.getOrNull()
                    if (mid != self) return@intercept ret

                    // ① 评论背景（本地图）+ 皮肤编号
                    runCatching { applySelfCardBg(comment) }.onFailure {
                        Logger.w(TAG, "applySelfCardBg fail " + it.javaClass.simpleName)
                    }

                    // ② 头像挂件（独立判断，不再抢占整条链路）
                    if (com.bilipnp.app.feature.roam.PendantFeature.enabled()) {
                        val url = GarbImageKeys.normalize(
                            Prefs.string(com.bilipnp.app.feature.roam.PendantFeature.K_PENDANT_URL),
                        )
                        if (url.startsWith("http")) {
                            runCatching { ensureSelfPendant(comment, cl, url) }
                                .onFailure {
                                    android.util.Log.e(
                                        "BiliNP-DIAG",
                                        "ensureSelfPendant fail " + it.javaClass.simpleName,
                                    )
                                }
                        }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG + "#faceget", true, ok,
            if (ok) "armed on BiliComment#getFace" else "hook() failed",
        )
        Logger.i(TAG, "comment_bg pendant getter armed=" + ok)
    }

    /**
     * 确保这条评论的模型里有 `UserPendant`，且挂件 URL 是本地那张。
     *
     * 结构（反编译实证）：`BiliComment.mMember` → `Member.userSailing`
     * → `UserSailing.pendant`（`UserPendant`，字段 `f16333image`）。
     * 三者都是 **Parcelable 普通类**（不是 protobuf），可直接 new + 反射写字段。
     */
    private fun ensureSelfPendant(comment: Any, cl: ClassLoader, url: String) {
        val member = runCatching {
            comment.javaClass.getField("mMember").also { it.isAccessible = true }.get(comment)
        }.getOrNull() ?: return
        val sailingField = runCatching {
            member.javaClass.getField("userSailing").also { it.isAccessible = true }
        }.getOrNull() ?: return
        var sailing = runCatching { sailingField.get(member) }.getOrNull()
        if (sailing == null) {
            val sailingCls = runCatching {
                Class.forName(
                    "com.bilibili.app.comm.comment2.model.BiliComment\$UserSailing", false, cl,
                )
            }.getOrNull() ?: return
            sailing = runCatching { sailingCls.getDeclaredConstructor().newInstance() }.getOrNull()
                ?: return
            runCatching { sailingField.set(member, sailing) }
        }
        val pendantField = runCatching {
            sailing.javaClass.getField("pendant").also { it.isAccessible = true }
        }.getOrNull() ?: return
        var pendant = runCatching { pendantField.get(sailing) }.getOrNull()
        if (pendant == null) {
            val pendantCls = runCatching {
                Class.forName(
                    "com.bilipnp.app.feature.roam".let {
                        "com.bilibili.app.comm.comment2.model.UserPendant"
                    },
                    false, cl,
                )
            }.getOrNull() ?: return
            pendant = runCatching { pendantCls.getDeclaredConstructor().newInstance() }.getOrNull()
                ?: return
            runCatching { pendantField.set(sailing, pendant) }
        }
        val imgField = runCatching {
            pendant.javaClass.getField("f16333image").also { it.isAccessible = true }
        }.getOrNull() ?: return
        val old = runCatching { imgField.get(pendant) as? String }.getOrNull()
        if (old == url) return
        if (runCatching { imgField.set(pendant, url) }.isSuccess) {
            if (pendGetHits++ < 5) {
                android.util.Log.e(
                    "BiliNP-DIAG",
                    "pendant set ok old.len=" + (old?.length ?: -1),
                )
            }
        }
    }

    /**
     * **自己那条评论的卡片背景 + 皮肤编号**（2026-12-07 实现）。
     *
     * 调用点：`BiliComment#getFace()` —— 9.21 评论区是 Compose 渲染，
     * `getUserCardBg()` / `CommentRpcKt` 全部零命中；`getFace()` 是每条评论必调的切口
     * （挂件也是在同一处打通的，见 12-07 排查文档）。
     *
     * 两件事一起做：
     * 1. `userSailing.userCardBg.image` 换成本地图（[commentCard] 合成的官方 972×162 版式）；
     * 2. 把**官方原始 URL** 记进 [selfCardUrls] —— 图片层
     *    （`LocalGarbImageHook`）靠它精确识别"自己那张卡"，
     *    接上原来依赖 `CommentRpcKt`（9.21 已不存在）的断链；别人的卡一律不碰。
     *
     * 开关只认分类自己的键：`roam.local.comment_bg.on` / `roam.local.comment_bg.badge`。
     */
    private fun applySelfCardBg(comment: Any) {
        val localOn = LocalGarbAssets.isOn("comment_bg")
        val badgeOn = Prefs.bool(K_BADGE)
        if (!localOn && !badgeOn) return
        // ★★ 2026-12-08：本函数现在还会从 `viewmodel/l#e(BiliComment)` 调用（**每条**评论都过），
        //   所以身份判定必须放在这里：只改自己的评论，别人的一个字节都不碰。
        val mid = runCatching {
            comment.javaClass.getField("mMid").getLong(comment)
        }.getOrDefault(-1L)
        val self = selfMid()
        if (self.isBlank() || mid.toString() != self) return
        if (applyLog.incrementAndGet() <= 5) {
            probe(
                "comment_bg.txt",
                "pass mid=" + mid + " localOn=" + localOn + " badgeOn=" + badgeOn +
                    " file=" + (LocalGarbAssets.localFile("comment_bg")?.name ?: "null"),
            )
        }
        val member = runCatching {
            comment.javaClass.getField("mMember").also { it.isAccessible = true }.get(comment)
        }.getOrNull() ?: return
        val sailing = runCatching {
            member.javaClass.getField("userSailing").also { it.isAccessible = true }.get(member)
        }.getOrNull() ?: return
        val card = runCatching {
            sailing.javaClass.getField("userCardBg").also { it.isAccessible = true }.get(sailing)
        }.getOrNull() ?: return
        // 字段名双保险：dex 里是 `image`，jadx 因命名冲突把它显示成 `f16332image`。
        val imgField = runCatching { card.javaClass.getField("image") }
            .recoverCatching { card.javaClass.getField("f16332image") }
            .getOrNull() ?: return
        runCatching { imgField.isAccessible = true }

        val raw = runCatching { imgField.get(card) as? String }.getOrNull()
        if (!raw.isNullOrBlank() && raw.startsWith("http")) {
            // 只存基址（去掉 `@缩放` / `?参数`），图片层比对才命中
            selfCardUrls.add(GarbImageKeys.normalize(raw).substringBefore('?').substringBefore('@'))
            // 防无限增长；清空后下一帧会重新记回来（只影响极短的一瞬）。
            if (selfCardUrls.size > 200) selfCardUrls.clear()
        }

        if (localOn) {
            val f = commentCard()
                ?: LocalGarbAssets.ensureLocalFile("comment_bg")
                ?: LocalGarbAssets.ensureLocalFile("card_bg")
            if (f != null) {
                val want = "file://" + f.absolutePath
                if (raw != want) {
                    runCatching { imgField.set(card, want) }.onSuccess {
                        if (cardSetHits++ < 5) Logger.i(TAG, "comment_bg model set ok")
                    }
                }
            }
        }
        if (badgeOn) patchFan(card)
    }

    /**
     * 皮肤编号：`UserCardBg.Fan.numDesc` + `isFan`。
     *
     * ★ 2026-12-07 反编译实证（`_scratch/host921-search/.../model/UserCardBg.java`）：
     *   `Fan.isFan` 在 dex 里是 **int**（`public int isFan;` / `@JSONField(name="is_fan")`），
     *   不是 boolean。旧的 `setBoolean` 每次都抛 IllegalArgumentException 被 runCatching
     *   吞掉 ⇒「启用皮肤编号」看起来打开了却永远没有编号。
     *   这里按字段**真实类型**写，boolean / int 两种宿主都能覆盖。
     */
    private fun patchFan(card: Any) {
        val num = number()
        if (num.isBlank()) return
        runCatching {
            val fanField = card.javaClass.getField("fan").also { it.isAccessible = true }
            var fan = fanField.get(card)
            if (fan == null) {
                val fanCls = Class.forName(CARD + "\$Fan", false, card.javaClass.classLoader)
                fan = fanCls.getDeclaredConstructor().newInstance()
                fanField.set(card, fan)
            }
            val fc = fan!!.javaClass
            runCatching {
                fc.getField("numDesc").also { it.isAccessible = true }.set(fan, num)
            }
            runCatching {
                val f = fc.getField("isFan").also { it.isAccessible = true }
                when (f.type) {
                    Int::class.javaPrimitiveType, Integer::class.java -> f.setInt(fan, 1)
                    java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> f.setBoolean(fan, true)
                }
            }
            runCatching {
                val colorField = fc.getField("color").also { it.isAccessible = true }
                if ((colorField.get(fan) as? String).isNullOrBlank()) {
                    colorField.set(fan, DEFAULT_FAN_COLOR)
                }
            }
            if (badgeHits++ < 5) Logger.i(TAG, "comment_bg badge set num=" + num)
        }.onFailure { Logger.w(TAG, "comment_bg badge failed " + it.javaClass.simpleName) }
    }

    /** 模型层换图成功次数（诊断）。 */
    @Volatile
    private var cardSetHits = 0

    /** 编号写入次数（诊断）。 */
    @Volatile
    private var badgeHits = 0

    /** `getPendant` 命中计数。 */
    @Volatile
    private var pendGetProbe = 0

    /** 挂件替换成功次数。 */
    @Volatile
    private var pendGetHits = 0

    /**
     * **评论头像挂件**：改 `BiliComment$Member.userSailing.pendant`（`UserPendant`）。
     *
     * 反编译实证（9.21）：
     * ```
     * BiliComment$Member
     *   public UserSailing userSailing;        // JSONField "user_sailing"
     * UserSailing
     *   @JSONField(name="pendant") public UserPendant pendant;
     * UserPendant
     *   public String f16333image;             // ← 挂件图 URL
     * ```
     * 评论列表是 Compose 渲染，protobuf getter 零命中，渲染读的就是这里。
     *
     * 只改自己那条（调用方已按 `mMid` 判过身份）。
     */
    private fun patchPendant(sailing: Any?) {
        if (sailing == null) return
        val url = com.bilipnp.app.feature.roam.GarbImageKeys
            .normalize(Prefs.string(com.bilipnp.app.feature.roam.PendantFeature.K_PENDANT_URL))
        if (!url.startsWith("http")) return
        if (!Prefs.bool(com.bilipnp.app.feature.roam.PendantFeature.K_PENDANT_ON) &&
            !Prefs.bool("roam.on.pendant")
        ) {
            return
        }
        // ★★ 2026-12-07：模型里的 `UserSailing` 是 **protobuf 生成类**
        //   （`com.bapis.bilibili.vas.garb.model.UserSailing`，extends GeneratedMessageLite），
        //   字段不可直接反射写；protobuf 的正确改法是
        //   `toBuilder()` → `setPendant(...)` → `build()`，再把新对象写回
        //   `BiliComment$Member.userSailing`（该字段是普通 public 字段，可写）。
        val curP = runCatching { sailing.javaClass.getMethod("getPendant").invoke(sailing) }
            .getOrNull()
        val curImg = curP?.let {
            runCatching { it.javaClass.getMethod("getImage").invoke(it) as? String }.getOrNull()
        }
        if (curImg == url) return

        val pendantCls = runCatching {
            Class.forName(
                "com.bapis.bilibili.vas.garb.model.UserPendant", false,
                sailing.javaClass.classLoader,
            )
        }.getOrNull() ?: return

        val newPendant = runCatching {
            val builder = if (curP != null) {
                curP.javaClass.getMethod("toBuilder").invoke(curP)
            } else {
                pendantCls.getMethod("newBuilder").invoke(null)
            }
            builder.javaClass.getMethod("setImage", String::class.java).invoke(builder, url)
            builder.javaClass.getMethod("build").invoke(builder)
        }.getOrNull() ?: return

        val freshSailing = runCatching {
            val sb = sailing.javaClass.getMethod("toBuilder").invoke(sailing)
            sb.javaClass.getMethod("setPendant", pendantCls).invoke(sb, newPendant)
            sb.javaClass.getMethod("build").invoke(sb)
        }.getOrNull() ?: return

        pendingSailing = freshSailing
        if (pendantHits++ < 5) {
            Logger.i(TAG, "comment_bg pendant built (cur.len=" + (curImg?.length ?: -1) + ")")
        }
    }

    /** 待写回 `Member.userSailing` 的新对象（[patchPendant] 产出）。 */
    @Volatile
    private var pendingSailing: Any? = null

    @Volatile
    private var pendantHits = 0

    /** 打印评论 item 里 card_pendant / fans_id 的屏幕坐标（一次即可）。 */    private fun dumpCardGeometry(holder: Any?) {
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
        // ★★ 2026-12-08：**先走统一实现**（BiliAccounts.get(ctx).mid()）——
        //   原来的 BiliAccountInfo 三条路径在 9.21 全部抛异常（真机日志实证
        //   `InvocationTargetException`），mid 恒空 ⇒ 评论背景 / 编号整条静默失效。
        runCatching { SelfMid.get() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "0" }
            ?.let {
                selfMidCache = it
                return it
            }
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
        // ★ 2026-12-07：兜底走统一实现（空间头图同款），避免这里取不到 mid
        //   时整条「评论背景 / 皮肤编号」链路静默失效。
        runCatching { SelfMid.get() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "0" }
            ?.let {
                selfMidCache = it
                Logger.i(TAG, "comment_bg selfMid via SelfMid=" + it.length)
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
        val callNo = getterHits.incrementAndGet()
        if (callNo <= 3) {
            probe(
                "comment_bg.txt",
                "getUserCardBg #" + callNo + " on=" + LocalGarbAssets.isOn("comment_bg") +
                    " badge=" + Prefs.bool(K_BADGE),
            )
        }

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
        // ★ 2026-12-07：把官方原始地址记下来，图片层（LocalGarbImageHook）靠它
        //   精确识别「自己那张卡」，别人的卡一律不碰。
        if (rawImage.startsWith("http")) {
            selfCardUrls.add(GarbImageKeys.normalize(rawImage).substringBefore('?').substringBefore('@'))
            if (selfCardUrls.size > 200) selfCardUrls.clear()
        }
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
        if (badgeOn) {
            // ★ 2026-12-07：编号写入统一走 [patchFan]。
            //   原来是内联的一段 `setBoolean("isFan")`，而 9.21 的 `Fan.isFan` 是 **int**
            //   ⇒ 每次抛 IllegalArgumentException 被吞，「启用皮肤编号」等于没实现。
            patchFan(card)
        }
    }

    /**
     * 卡片编号（用于识别「自己那张卡」）。
     *
     * ★ 2026-12-08 **自适应**：真实卡号由 [installProtoCardRecorder] 从
     *   `ReplyInfo#getMemberV2().getGarb().getCardNumber()` 自动学习写回，
     *   换手机 / 换账号都会重新学到，**不写死任何值**。
     *
     * 配置为空时返回空串（而不是回落到空间头图那个随机编号）——
     * 空串会让调用方跳过替换，等学到真实卡号后自然命中。
     */
    private fun cardNumber(): String {
        val own = Prefs.string(K_CARD_NUMBER).trim()
        return if (own.isNotBlank()) stripNo(own) else ""
    }

    /** 「评论背景 → 卡片编号」配置键（留空 = 用空间头图那个编号）。 */
    const val K_CARD_NUMBER = "roam.comment_bg.card_number"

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
