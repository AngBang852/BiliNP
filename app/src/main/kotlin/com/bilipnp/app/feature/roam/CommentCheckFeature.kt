package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.ui.nativeui.NoticeDialog
/**
 * 「报告评论审查结果」的装钩层（site 110）。
 *
 * 链路：观察 `KReplyMoss.addReply` / `KAddReplyResp` 的成功回包 → 取 rpid + oid/type/root →
 * [GuestCommentChecker] 用**匿名设备标识**（无登录态）复查 `/x/v2/reply/detail` →
 * 游客能精确查到该 rpid ⇒ 评论通过；连续三次游客明确查不到 ⇒ 评论被屏蔽。
 *
 * 不再使用宿主的 `ReplyMoss.replyInfo` 判定：9.21 上它对新评论长期返回默认实例，
 * 无法区分「索引延迟」与「被折叠」，旧实现因此误报。游客视角才是「其他用户能否看到」的
 * 直接证据。
 *
 * 网络错误、风控（-352/-403）等一律不计入证据，继续复查；绝不猜测结论。
 */
internal object CommentCheckFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "comment_check"

    // 2026-12-13 锚点化（anchors/anchors.json）：
    //   roam.comment.moss.add   -> ReplyMoss#addReply(AddReplyReq, MossResponseHandler)
    //   roam.comment.kreply.add -> KReplyMoss#addReply(KAddReplyReq, Continuation)
    private const val ANCHOR_MOSS_ADD = "roam.comment.moss.add"
    private const val ANCHOR_KREPLY_ADD = "roam.comment.kreply.add"

    private val main = Handler(Looper.getMainLooper())
    private val statuses = linkedMapOf<Int, String>()
    private val pendingChecks = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** 最近一次发布请求（coroutine 与响应构造器两个观察点的配对用），15 秒内有效。 */
    @Volatile private var lastAddReq: Any? = null
    @Volatile private var lastAddReqAt: Long = 0L

    private var appCtx: Context? = null

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(CommentCheckPolicy.KEY)

    internal fun install(xp: IHookBridge, cl: ClassLoader, appContext: Context) {
        statuses.clear()
        pendingChecks.clear()
        lastAddReq = null
        appCtx = runCatching { appContext.applicationContext }.getOrNull()

        // 9.21 的 moss okhttp interceptor 类已消失；优先走 ReplyMoss.addReply /
        // executeAddReply 的 protobuf 响应。装不上再退回旧 okhttp 面。
        if (installMossAddReply(xp, cl)) {
            Logger.i(
                "roam",
                "comment_check batch20: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                    "  [site110 ReplyMoss.addReply/executeAddReply -> anonymous guest detail]",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        val outcome = OkHttpJsonRewrite.armObserve(
            xp, cl,
            F, CommentCheckPolicy.SITE, CommentCheckPolicy.SIG,
            on = enabled(),
            path = CommentCheckPolicy.PATH_ADD,
            tag = TAG,
            isTarget = { CommentCheckPolicy.isAddReply(it) },
            observe = { request, text -> onAddReply(cl, request, text) },
        )
        register(outcome.resolved, outcome.armed, outcome.reason)

        Logger.i(
            "roam",
            "comment_check batch20: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site110 POST ${CommentCheckPolicy.PATH_ADD} -> anonymous guest detail]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /** 9.21：挂 ReplyMoss.addReply 的异步 handler + executeAddReply 同步返回。 */
    private fun installMossAddReply(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val handlerCls = Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, cl)
        // 下面两处（executeAddReply / suspendAddReply）仍按「类 + 请求类型」筛选，
        // 暂未锚点化：它们各有独立签名，等主链路验证稳定后再迁。
        val mossCls = Class.forName(CommentCheckPolicy.MOSS_CLASS, false, cl)
        val reqCls = Class.forName("com.bapis.bilibili.main.community.reply.v1.AddReplyReq", false, cl)
        var armed = 0

        // ★ 2026-12-13 锚点化：`addReply(AddReplyReq, MossResponseHandler)` 的
        //   参数类型区分由 anchors.json 的 paramTypes 负责，这里不再逐个比对 Class 对象。
        val add = AnchorResolver.resolveMethod(ANCHOR_MOSS_ADD, cl)
        if (add != null) {
            Logger.i("roam", "comment_check: ReplyMoss.addReply found via anchor, installing")
            add.isAccessible = true
            xp.hook(add)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#ReplyMoss.addReply"))
                .intercept { chain ->
                    val req = chain.args.getOrNull(0)
                    val origin = chain.args.getOrNull(1)
                    if (origin == null || !handlerCls.isInstance(origin)) return@intercept chain.proceed()
                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        handlerCls.classLoader, arrayOf(handlerCls),
                    ) { _, method, args ->
                        if (method.name == "onNext") {
                            runCatching { handleAddResp(chain.args.getOrNull(0), args?.firstOrNull()) }
                        }
                        try {
                            method.invoke(origin, *(args ?: emptyArray()))
                        } catch (e: java.lang.reflect.InvocationTargetException) {
                            throw e.cause ?: e
                        }
                    }
                    chain.proceed(arrayOf<Any?>(req, proxy))
                }
            armed++
        }

        // 9.21 UI 实际走 Kotlin 版 KReplyMoss.addReply；这里只负责把请求暂存下来，
        // 真正的响应由 KAddReplyResp 构造器观察点拿到（suspend 的返回值是 COROUTINE_SUSPENDED）。
        runCatching {
            val kAdd = AnchorResolver.resolveMethod(ANCHOR_KREPLY_ADD, cl)
            if (kAdd != null) {
                kAdd.isAccessible = true
                xp.hook(kAdd)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#KReplyMoss.addReply"))
                    .intercept { chain ->
                        chain.args.getOrNull(0)?.let {
                            lastAddReq = it
                            lastAddReqAt = android.os.SystemClock.elapsedRealtime()
                        }
                        chain.proceed()
                    }
                armed++
                Logger.i("roam", "comment_check: KReplyMoss.addReply hooked via anchor")
            }
        }.onFailure { Logger.w("roam", "comment_check KReplyMoss hook failed: ${it.javaClass.simpleName}") }

        // suspend 版 proceed 返回 COROUTINE_SUSPENDED，不能从返回值取响应；
        // 直接观察 KAddReplyResp 的实例构造（反序列化回包必然经过这里）。
        runCatching {
            val respCls = Class.forName("com.bapis.bilibili.main.community.reply.v1.KAddReplyResp", false, cl)
            for (ctor in respCls.declaredConstructors) {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#KAddReplyResp.ctor${ctor.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { handleKAddResp(chain.thisObject) }
                        r
                    }
                armed++
            }
            Logger.i("roam", "comment_check: KAddReplyResp constructors hooked")
        }.onFailure { Logger.w("roam", "comment_check KAddReplyResp hook failed: ${it.javaClass.simpleName}") }

        // 旧版 Kotlin suspend 扩展兜底。
        runCatching {
            val ktx = Class.forName("com.bapis.bilibili.main.community.reply.v1.ReplyMossKtxKt", false, cl)
            val suspend = ktx.declaredMethods.firstOrNull {
                it.name == "suspendAddReply" && it.parameterCount == 3 &&
                    it.parameterTypes[1] == reqCls
            }
            if (suspend != null) {
                suspend.isAccessible = true
                xp.hook(suspend)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#suspendAddReply"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { handleAddResp(chain.args.getOrNull(1), r) }
                        r
                    }
                armed++
                Logger.i("roam", "comment_check: ReplyMossKtxKt.suspendAddReply hooked")
            }
        }.onFailure { Logger.w("roam", "comment_check suspend hook failed: ${it.javaClass.simpleName}") }

        val exec = mossCls.declaredMethods.firstOrNull {
            it.name == "executeAddReply" && it.parameterCount == 1 && it.parameterTypes[0] == reqCls
        }
        if (exec != null) {
            Logger.i("roam", "comment_check: executeAddReply found, installing")
            exec.isAccessible = true
            xp.hook(exec)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#ReplyMoss.executeAddReply"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching { handleAddResp(chain.args.getOrNull(0), r) }
                    r
                }
            armed++
        }

        register(true, armed > 0, if (armed > 0) "ReplyMoss.addReply/executeAddReply armed" else "ReplyMoss.addReply not found")
        armed > 0
    }.getOrDefault(false)

    private data class PublishedComment(
        val target: GuestCommentChecker.Target,
        val picture: Boolean,
    )

    /** Kotlin 版 KAddReplyResp：getReply().getId()。请求从最近一次 addReply 暂存中配对。 */
    private fun handleKAddResp(resp: Any?) {
        if (!enabled() || resp == null) return
        Logger.i("roam", "$TAG: K add response cls=${resp.javaClass.name}")
        val reply = CompatReflect.callMethod(resp, "getReply") ?: return
        val rpid = (CompatReflect.callMethod(reply, "getId") as? Number)?.toLong() ?: return
        if (rpid <= 0L) return
        val req = lastAddReq
            ?.takeIf { android.os.SystemClock.elapsedRealtime() - lastAddReqAt < 15_000L }
        val pictures = req?.let { CompatReflect.callMethod(it, "getPictures") as? List<*> }
        val published = publishedFrom(req, reply, rpid, pictures?.isNotEmpty() == true) ?: return
        Logger.i("roam", "$TAG: K published target ready picture=${published.picture}")
        scheduleCheck(published)
    }

    /** Java 版：从 AddReplyResp 取 rpid，从 AddReplyReq 取 oid/type/root 与图片数。 */
    private fun handleAddResp(req: Any?, resp: Any?) {
        if (!enabled() || resp == null) return
        if (resp.javaClass.name.endsWith("CoroutineSingletons")) return
        Logger.i("roam", "$TAG: add response cls=${resp.javaClass.name}")
        val reply = CompatReflect.callMethod(resp, "getReply") ?: return
        val rpid = (CompatReflect.callMethod(reply, "getId") as? Number)?.toLong() ?: return
        if (rpid <= 0L) return
        val picture = ((CompatReflect.callMethod(req, "getPicturesCount") as? Number)?.toInt() ?: 0) > 0
        val published = publishedFrom(req, reply, rpid, picture) ?: return
        Logger.i("roam", "$TAG: published target ready picture=$picture")
        scheduleCheck(published)
    }

    /**
     * oid/type/root 的位置随宿主版本变化：老版在 AddReplyReq 顶层，9.21 在 `req.replyReq`，
     * 也可能直接出现在 ReplyInfo 回包里。四层依次尝试，取不到就放弃本次（不猜目标）。
     */
    private fun publishedFrom(req: Any?, reply: Any?, rpid: Long, picture: Boolean): PublishedComment? {
        fun number(name: String): Number? =
            nestedNumber(req, name) ?: nestedNumber(reply, name)

        val oid = number("getOid")?.toLong()?.takeIf { it > 0L } ?: return null
        val type = number("getType")?.toInt()?.takeIf { it > 0 } ?: return null
        val root = number("getRoot")?.toLong()?.coerceAtLeast(0L) ?: 0L
        return PublishedComment(GuestCommentChecker.Target(oid, type, rpid, root), picture)
    }

    /** 顶层取不到时再往 `getReplyReq()` 里找一层。 */
    private fun nestedNumber(obj: Any?, name: String): Number? {
        obj ?: return null
        (CompatReflect.callMethod(obj, name) as? Number)?.let { return it }
        val nested = CompatReflect.callMethod(obj, "getReplyReq")
        return CompatReflect.callMethod(nested, name) as? Number
    }

    /** 旧 okhttp 面：只在 `code == 0` 且拿得到完整评论目标时才排检查。 */
    private fun onAddReply(cl: ClassLoader, request: Any?, text: String?) {
        if (!enabled()) return
        if (CommentCheckPolicy.codeOf(text) != 0) return
        val rpid = CommentCheckPolicy.rpidOf(text) ?: return
        val body = requestBodyText(request, cl)
        val oid = CommentCheckPolicy.formField(body, "oid")?.toLongOrNull()?.takeIf { it > 0L } ?: return
        val type = CommentCheckPolicy.formField(body, "type")?.toIntOrNull()?.takeIf { it > 0 } ?: return
        val root = CommentCheckPolicy.formField(body, "root")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val picture = CommentCheckPolicy.hasPicture(body)
        val published = PublishedComment(GuestCommentChecker.Target(oid, type, rpid, root), picture)
        Logger.i("roam", "$TAG: published target ready picture=$picture")
        scheduleCheck(published)
    }

    /** 同一次发布可能被多个观察点重复触发，按 rpid 只排一条检查链。 */
    private fun scheduleCheck(published: PublishedComment) {
        val rpid = published.target.rpid
        if (!pendingChecks.add(rpid)) {
            Logger.i("roam", "$TAG: duplicate publish ignored rpid=$rpid")
            return
        }
        main.postDelayed(
            { checkAsync(published, attempt = 0, misses = 0) },
            CommentCheckPolicy.QUICK_DELAY_MS,
        )
    }

    /**
     * 第 0 次（500ms）只用于确认评论已入库，不展示结论；
     * 之后每 10 秒复查一次：游客可见 ⇒ 通过；连续 3 次明确不可见 ⇒ 屏蔽；
     * 接口异常（RETRY）不计入证据，继续查。
     */
    private fun checkAsync(published: PublishedComment, attempt: Int, misses: Int) {
        Thread {
            if (!pendingChecks.contains(published.target.rpid)) return@Thread
            val result = runCatching { GuestCommentChecker.check(published.target) }
                .getOrDefault(GuestCommentChecker.Result.RETRY)
            main.post {
                if (!enabled() || !pendingChecks.contains(published.target.rpid)) {
                    pendingChecks.remove(published.target.rpid)
                    return@post
                }
                Logger.i("roam", "$TAG: guest result=$result attempt=$attempt misses=$misses")
                when (result) {
                    GuestCommentChecker.Result.VISIBLE -> {
                        if (attempt == 0) {
                            scheduleNext(published, attempt, misses = 0)
                        } else {
                            pendingChecks.remove(published.target.rpid)
                            report(CommentCheckPolicy.Verdict.VALID)
                        }
                    }
                    GuestCommentChecker.Result.NOT_VISIBLE -> {
                        val nextMisses = CommentCheckPolicy.nextMisses(attempt, misses)
                        if (CommentCheckPolicy.shouldBlock(nextMisses)) {
                            pendingChecks.remove(published.target.rpid)
                            report(CommentCheckPolicy.Verdict.BLOCKED)
                        } else {
                            scheduleNext(published, attempt, nextMisses)
                        }
                    }
                    GuestCommentChecker.Result.RETRY -> {
                        if (attempt > 0 && attempt % 6 == 0) reportPending()
                        scheduleNext(published, attempt, misses = 0)
                    }
                }
            }
        }.also { it.isDaemon = true }.start()
    }

    private fun scheduleNext(published: PublishedComment, attempt: Int, misses: Int) {
        main.postDelayed(
            { checkAsync(published, attempt + 1, misses) },
            CommentCheckPolicy.recheckDelayMs(attempt, published.picture),
        )
    }

    /** 接口持续异常时提示一次（可手动停止），但不产生任何审核结论。 */
    private fun reportPending() {
        val act = HostActivity.resolve(appCtx) ?: return
        // 2027-01-02：模块主题弹窗（NoticeDialog）——跟随模块界面风格/深浅/主题色/字体，
        // 不再用系统 AlertDialog（它的标题栏/按钮/底色由宿主主题决定，和模块菜单不搭）。
        runCatching {
            NoticeDialog.show(
                act,
                title = "评论复查中",
                body = "游客复查接口暂时无响应，仍在继续复查，不会猜测审核结果。",
                positive = "继续",
                onPositive = {},
            )
        }
    }

    private fun report(verdict: CommentCheckPolicy.Verdict) {
        val msg = CommentCheckPolicy.message(verdict)
        Logger.i("roam", "$TAG: verdict=${verdict.name} -> $msg")
        val act = HostActivity.resolve(appCtx)
        Logger.i("roam", "$TAG: report context=${act?.javaClass?.simpleName ?: "app"}")
        if (act != null) {
            // 2027-01-02：模块主题弹窗（NoticeDialog）。返回 null = 没能弹出（宿主不在前台等）→ 走下面的 Toast 兜底。
            val shown = runCatching {
                NoticeDialog.show(
                    act,
                    title = "评论审查结果",
                    body = msg,
                    positive = "知道了",
                    onPositive = {},
                ) != null
            }.getOrDefault(false)
            if (shown) return
        }
        val ctx = appCtx ?: return
        runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
    }

    /** 读表单请求体（`RequestBody.writeTo(okio.Buffer)` → `Buffer.readUtf8()`）。拿不到返 null。 */
    private fun requestBodyText(request: Any?, cl: ClassLoader): String? = runCatching {
        val body = CompatReflect.callMethod(request ?: return null, "body") ?: return null
        val bufferCls = Class.forName("okio.Buffer", false, cl)
        val buffer = bufferCls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        if (!CompatReflect.invokeVoid(body, "writeTo", buffer)) return null
        CompatReflect.callMethod(buffer, "readUtf8") as? String
    }.getOrNull()

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, CommentCheckPolicy.SITE, CommentCheckPolicy.SIG, resolved, armed, reason)
        statuses[CommentCheckPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
