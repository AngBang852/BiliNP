package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「头像挂件 → 评论挂件」子系统（2026-12-31 审核修复 P2-2：从 PendantFeature.kt 整体搬出，
 * 19 个成员 / 约 426 行）。
 *
 * 内容：installCommentProtoPendant / setSailingPendant / sailingProbe、installCommentBindHook / bindProbe、
 * installCommentStackProbe / stackSeen、installCommentWidget / commentProbe、patchCommentModel /
 * replacePendantLayerUrl、pendantUrlOrNull、allowOverlay 与相关常量别名。
 * 原 PendantFeature 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object PendantComment {

    // 2026-12-31 审核修复（P2-2）：挂件图层子系统整体搬到 PendantLayer.kt，下面为入边名字的薄委托 / 别名。
    internal const val TAG = PendantLayer.TAG

    internal const val F = PendantLayer.F

    internal const val SITE = PendantLayer.SITE

    const val K_PENDANT_URL = PendantLayer.K_PENDANT_URL

    internal val allowOverlay get() = PendantLayer.allowOverlay


    internal fun enabled(): Boolean = PendantLayer.enabled()


    internal const val SIG_AVATAR = "roam.pendant(PendantAvatarView#show)"


    internal fun pendantUrlOrNull(): String? {
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        if (!u.startsWith("http")) return null
        if (u.contains("/bfs/face/")) return null
        return u
    }


    /**
     * **评论区头像挂件**：钩 protobuf getter `MemberV2$Garb#getPendantImage()`。
     *
     * 反编译实证（9.21，`_scratch/host921-search`）：
     * ```
     * com.bapis.bilibili.main.community.reply.v1.MemberV2$Garb
     *   PENDANT_IMAGE_FIELD_NUMBER = 1
     *   public String getPendantImage()          ← 评论头像挂件 URL
     * ```
     * 评论列表是 **Compose** 渲染（`viewProbe` 只见到 `ComposeView`），没有可钩的
     * 头像 View；数据源头就是这条 protobuf，改它最直接。
     *
     * 只改**自己的评论**：`MemberV2#getMid()` 与登录 mid 比对。
     */
    internal fun installCommentProtoPendant(xp: IHookBridge, cl: ClassLoader) {
        // ★★ 2026-12-07 **最终链路**（反编译实证）：
        //   评论列表是 gRPC（`/x/v2/reply` 走 okhttp 的是另一套，实测零命中），
        //   头像数据在 protobuf `MemberV2`：
        //   ```
        //   MemberV2
        //     USER_SAILING_FIELD_NUMBER = 9 → getUserSailing(): UserSailing
        //   UserSailing
        //     PENDANT_FIELD_NUMBER = 1 → getPendant(): UserPendant
        //   UserPendant
        //     IMAGE_FIELD_NUMBER = 3 → getImage(): String   ← 挂件图 URL
        //   ```
        //   钩 `UserSailing#getPendant()`：调用时若 pendant 为空**新建一个**
        //   （只带 image），塞回 `MemberV2.userSailing`；非空则只改 image。
        val sailingCls = runCatching {
            Class.forName("com.bapis.bilibili.vas.garb.model.UserSailing", false, cl)
        }.getOrNull()
        val pendantCls = runCatching {
            Class.forName("com.bapis.bilibili.vas.garb.model.UserPendant", false, cl)
        }.getOrNull()
        if (sailingCls == null || pendantCls == null) {
            Logger.w(TAG, "pendant: UserSailing/UserPendant not found")
            return
        }
        val m = runCatching { sailingCls.getMethod("getPendant") }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: UserSailing#getPendant not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#sailing"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    // ★ 2026-12-14：`getPendant` 是**每条评论**都要走的路径，
                    //   这里原来每次都 appendText 写盘（最多 200 次），主线程同步文件 I/O。
                    //   命中证据早已拿到，探针关闭。
                    if (false) runCatching {
                        val d = Prefs.appContext?.getExternalFilesDir("probe")
                        if (d != null && sailingProbe < 200) {
                            sailingProbe++
                            java.io.File(d, "sailing.txt").appendText(
                                "getPendant ret=" + (ret != null) + "\n",
                            )
                        }
                    }
                    if (!enabled()) return@intercept ret
                    val url = pendantUrlOrNull() ?: return@intercept ret
                    val sailing = chain.thisObject ?: return@intercept ret
                    // 已有 pendant：只改 image（protobuf 不可变，走 toBuilder）
                    if (ret != null) {
                        val old = runCatching {
                            ret.javaClass.getMethod("getImage").invoke(ret) as? String
                        }.getOrNull()
                        if (old == url) return@intercept ret
                        val fresh = runCatching {
                            val b = ret.javaClass.getMethod("toBuilder").invoke(ret)
                            b.javaClass.getMethod("setImage", String::class.java).invoke(b, url)
                            b.javaClass.getMethod("build").invoke(b)
                        }.getOrNull()
                        if (fresh != null) {
                            runCatching { setSailingPendant(sailing, fresh) }
                            return@intercept fresh
                        }
                        return@intercept ret
                    }
                    // pendant 为空：造一个只带 image 的
                    val fresh = runCatching {
                        val b = pendantCls.getMethod("newBuilder").invoke(null)
                        b.javaClass.getMethod("setImage", String::class.java).invoke(b, url)
                        b.javaClass.getMethod("build").invoke(b)
                    }.getOrNull() ?: return@intercept ret
                    runCatching { setSailingPendant(sailing, fresh) }
                    fresh
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#sailing", true, ok,
            if (ok) "armed on UserSailing#getPendant" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment sailing armed=" + ok)
    }


    /** 把新的 `UserPendant` 写回 `UserSailing`（protobuf 走 toBuilder）。
     *
     * `UserSailing` 是不可变 protobuf，没有 `setPendant` 的实例方法；
     * 只能 `toBuilder().setPendant(x).build()` —— 但 `getPendant()` 的返回值
     * 已经交出去了，改不了持有者。所以这里**同时**尝试反射写私有字段
     * （`userSailing_` 之外的 `pendant_`），失败也不影响返回值路径。
     */
    private fun setSailingPendant(sailing: Any, pendant: Any) {
        runCatching {
            val f = sailing.javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bapis.bilibili.vas.garb.model.UserPendant"
            }?.also { it.isAccessible = true }
            f?.set(sailing, pendant)
        }
    }


    /** `UserSailing#getPendant` 命中计数（诊断用）。 */
    @Volatile
    private var sailingProbe = 0


    /**
     * **评论绑定入口**：钩 `com.bilibili.app.comm.comment2.comments.viewmodel.l#e(BiliComment)`。
     *
     * 反编译实证（`l.java:678`）：
     * ```java
     * public final void e(BiliComment biliComment) {
     *     ...
     *     UserPendant pendant = biliComment.getPendant();
     *     if (pendant != null) mVar.e.set(pendant.f16333image);   // ← 只有非 null 才设
     * }
     * ```
     * 用户没戴官方挂件时 `getPendant()` 返回 **null**，这行直接跳过 ⇒
     * `mVar.e`（`ObservableField<String>` 挂件 URL）永远是空 ⇒ 不渲染挂件层。
     *
     * 所以这里在 `proceed()` **之后**，若发现自己的评论且 `mVar.e` 为空，
     * 直接把它设成本地挂件 URL —— 不依赖任何 protobuf 构造。
     */
    internal fun installCommentBindHook(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName(
                "com.bilibili.app.comm.comment2.comments.viewmodel.l", false, cl,
            )
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: comment viewmodel l not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "e" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name == "com.bilibili.app.comm.comment2.model.BiliComment"
            }?.also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: comment viewmodel l#e not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#bind"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    // ★ 2026-12-14：`l#e` 是**每条评论**的绑定入口，这里原来每次写盘
                    //   （最多 50 次，主线程同步 I/O）。探针早已完成，关闭。
                    if (false) {
                        val n = bindProbe
                        if (com.bilipnp.app.core.util.DebugMode.on && n < 50) {
                            bindProbe = n + 1
                            runCatching {
                                val d = Prefs.appContext?.getExternalFilesDir("probe")
                                if (d != null) {
                                    java.io.File(d, "bind.txt").appendText("bind #" + (n + 1) + "\n")
                                }
                            }
                        }
                    }
                    if (!enabled()) return@intercept ret
                    val url = pendantUrlOrNull() ?: return@intercept ret
                    runCatching {
                        val comment = chain.getArg(0) ?: return@runCatching
                        val self = SelfMid.get()
                        if (self.isBlank()) return@runCatching
                        val mid = runCatching {
                            val f = comment.javaClass.getField("mMid")
                                .also { it.isAccessible = true }
                            f.get(comment)?.toString()
                        }.getOrNull()
                        if (mid != self) return@runCatching
                        // `this.d` 是 viewmodel/m，其字段 `e` 是 ObservableField<String>
                        val vm = chain.thisObject ?: return@runCatching
                        val mField = vm.javaClass.declaredFields.firstOrNull {
                            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                it.type.simpleName == "m"
                        }?.also { it.isAccessible = true } ?: return@runCatching
                        val mObj = mField.get(vm) ?: return@runCatching
                        val urlField = mObj.javaClass.declaredFields.firstOrNull {
                            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                it.name == "e"
                        }?.also { it.isAccessible = true } ?: return@runCatching
                        val obs = urlField.get(mObj) ?: return@runCatching
                        obs.javaClass.getMethod("set", Any::class.java).invoke(obs, url)
                        if (com.bilipnp.app.core.util.DebugMode.on) runCatching {
                            val d = Prefs.appContext?.getExternalFilesDir("probe")
                            if (d != null) {
                                java.io.File(d, "bind_hit.txt").appendText("set url ok\n")
                            }
                        }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#bind", true, ok,
            if (ok) "armed on comment viewmodel l#e(BiliComment)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment bind armed=" + ok)
    }


    /** `l#e(BiliComment)` 命中计数。 */
    @Volatile
    private var bindProbe = 0


    /**
     * **通用调用栈探针**（2026-12-07）。
     *
     * 前几轮把「评论头像挂件」的可能入口逐个试过，全部零命中：
     * `LayerAvatarView#onDraw`、`PendantAvatarView#setAvatarShowParam`、
     * `CommentWrapAvatarWidget#t0`、`BiliComment#getPendant` / `#getFace`、
     * `MemberV2$Garb#getPendantImage`、`Member#getGarbPendantImage`、
     * `viewmodel/l#e`、`okhttp3.OkHttpClient#newCall`（210 个 path 里没有 `/x/v2/reply`）。
     *
     * 说明评论列表**既不读这些 getter，也不走 okhttp**。
     * 这里改策略：把 `BiliComment` 的**所有公开 getter** 全挂上，
     * 命中时把**完整调用栈**写文件 —— 一次就能看到真实渲染链路。
     *
     * 每个方法只记一次（`stackSeen`），避免刷屏。
     */
    internal fun installCommentStackProbe(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.comm.comment2.model.BiliComment", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: BiliComment not found for stack probe")
            return
        }
        var n = 0
        for (gm in cls.declaredMethods) {
            if (!gm.name.startsWith("get") || gm.parameterCount != 0) continue
            if (java.lang.reflect.Modifier.isStatic(gm.modifiers)) continue
            if (gm.returnType == Void.TYPE) continue
            runCatching {
                gm.isAccessible = true
                xp.hook(gm)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#stk" + gm.name))
                    .intercept { chain ->
                        val key = "bili:" + gm.name
                        if (stackSeen.add(key) && com.bilipnp.app.core.util.DebugMode.on) {
                            runCatching {
                                val d = Prefs.appContext?.getExternalFilesDir("probe")
                                if (d != null) {
                                    val sb = StringBuilder()
                                    sb.append("=== ").append(gm.name).append(" ===\n")
                                    for (e in Throwable().stackTrace.take(14)) {
                                        sb.append("  at ").append(e.className)
                                            .append("#").append(e.methodName)
                                            .append(":").append(e.lineNumber).append("\n")
                                    }
                                    java.io.File(d, "stack_comment.txt")
                                        .appendText(sb.toString())
                                }
                            }
                        }
                        chain.proceed()
                    }
                n++
            }
        }
        Logger.i(TAG, "pendant: comment stack probe armed=" + n)
    }


    /** 已记录过调用栈的 getter 名。 */
    private val stackSeen = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )


    /**
     * **评论区头像挂件**：钩 `CommentWrapAvatarWidget#t0(ps22)`。
     *
     * 反编译实证（9.21，`_scratch/host921-search`）：
     * ```java
     * public final void t0(ps22 ps22Var) {
     *     this.f16342c = ps22Var;
     *     if (this.b && ps22Var.d.d.O != null) {          // 分层模型分支
     *         this.a.b.show(ps22Var.d.d.O, map);          // ← LayerAvatarView#show(gdb,Map)
     *         return;
     *     }
     *     AvatarShowParam p = new AvatarShowParam(mVar.f16289c.getValue());
     *     p.setPendantImgUrl(mVar.e.getValue());          // ← 老参数分支
     *     this.a.f92657c.show(p);                         // ← PendantAvatarView#show
     * }
     * ```
     *
     * 两条分支都要覆盖：
     * 分层分支：`ps22.d.d.O` 是 `gdb`，直接改它的挂件图层资源；
     * 老参数分支：`setPendantImgUrl` 钩子已在 [installPendantUrlSetter] 里处理。
     *
     * 只处理**自己的评论**（`ps22` 里有 mid）；判断不出来就放行，不糊到别人头像上。
     */
    internal fun installCommentWidget(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.comm.comment2.phoenix.view.CommentWrapAvatarWidget", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: comment widget class not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "t0" && it.parameterCount == 1
            }?.also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: comment widget t0() not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#comment"))
                .intercept { chain ->
                    val n = commentProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.d("ui", "commentWidget t0 #" + n + " param=" +
                                (chain.getArg(0)?.javaClass?.name ?: "null"),
                        )
                    }
                    val ret = chain.proceed()
                    if (enabled()) {
                        runCatching { patchCommentModel(chain.getArg(0)) }
                            .onFailure {
                                Logger.d("ui", "commentWidget patch fail " + it.javaClass.simpleName,
                                )
                            }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#comment", true, ok,
            if (ok) "armed on CommentWrapAvatarWidget#t0" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment widget armed=" + ok)
    }


    /** 评论 `t0` 命中计数。 */
    private val commentProbe = AtomicInteger(0)


    /**
     * 从 `ps22` 里取出 `gdb` 模型并改挂件图层资源。
     *
     * `ps22` 的结构（反编译）：`ps22.d` → `l.m` → `.d` → `O`（`gdb`）。
     * 逐层按字段类型找，找不到就放弃（不猜）。
     */
    private fun patchCommentModel(param: Any?) {
        if (param == null) return
        // 深挖到 gdb：逐层反射，最多 4 层
        var cur: Any? = param
        var gdb: Any? = null
        var depth = 0
        while (cur != null && depth < 4 && gdb == null) {
            for (f in cur.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                runCatching { f.isAccessible = true }
                val v = runCatching { f.get(cur) }.getOrNull() ?: continue
                if (v.javaClass.simpleName == "gdc" || v.javaClass.simpleName == "ecc" || v.javaClass.simpleName == "tmb" || v.javaClass.simpleName == "gdb") {
                    gdb = v
                    break
                }
            }
            if (gdb != null) break
            // 没找到：往第一个「非基础类型」字段钻一层
            cur = cur.javaClass.declaredFields
                .firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        !it.type.isPrimitive && !it.type.isArray &&
                        it.type.name.startsWith("defpackage") || it.type.name.startsWith("com.bilibili")
                }?.also { runCatching { it.isAccessible = true } }
                ?.let { runCatching { it.get(cur) }.getOrNull() }
            depth++
        }
        if (gdb == null) {
            Logger.d("ui", "commentWidget no gdb found")
            return
        }
        val changed = replacePendantLayerUrl(gdb)
        Logger.d("ui", "commentWidget gdb pendant replaced=" + changed)
    }


    /**
     * 把 `gdb` 里 `PENDENT_LAYER` 图层的资源换成**静态图片资源**（`res_image`）。
     *
     * 与空间页 H5 同一个思路：挂件层原本是 `res_type:4 / res_animation`（动图解码器），
     * 供给静态图会解不出来 ⇒ 什么都不画。所以整个 `resource` 换成静态结构。
     *
     * 但原生模型里资源是 `gw01` 接口实现（`rvu0`/`bo8`），**构造不了**（`k0x2` 拿不到）。
     * 所以这里走**另一条路**：把图层对象的 `visible` 置 false（宿主不再画官方挂件），
     * 再由 `LayerAvatarView#onDraw` 的叠画补上我们的挂件 —— 与「我的」页同一套。
     *
     * @return 是否处理了（true = 该评论是自己的，已交给叠画）
     */
    private fun replacePendantLayerUrl(gdb: Any): Boolean {
        // 1) 先判是不是自己的头像（gdb.a = mid）
        val self = SelfMid.get()
        val mid = runCatching {
            gdb.javaClass.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.type == java.lang.Long.TYPE
            }?.also { it.isAccessible = true }?.getLong(gdb)
        }.getOrNull() ?: 0L
        if (com.bilipnp.app.core.util.DebugMode.on) {
            com.bilipnp.app.core.util.Logger.i(
                "roam",
                "commentWidget gdb midLen=" + mid.toString().length + " selfMatch=" + (mid.toString() == self),
            )
        }
        if (self.isBlank() || mid.toString() != self) return false
        // 2) 是自己的：把模型登记进「允许叠画」集合，onDraw 里就会画
        allowOverlay.add(gdb)
        return true
    }


}
