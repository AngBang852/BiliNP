package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 「报告评论审查结果」的装钩层（批次20，site 110）。
 *
 * 链路：`com.bilibili.lib.moss.util.a#intercept` 命中 `POST /x/v2/reply/add` 且响应 `code == 0` →
 * 取 `data.rpid`（附带从表单请求体取 `oid` / `pictures`）→ 500ms 后 `ReplyMoss#replyInfo(rpid)` 快查 →
 * 结果「有效」则 8s（带图 15s）后复查一次；异常时按时序用 Toast 报告。
 *
 * 为什么走 okhttp 而不是 Moss 钩子：7.4.0 的 `ReplyMoss` **没有**「发评论」方法
 * （实测只有 atSearch/detailList/dialogList/mainList/previewList/replyInfo/searchItem/
 * searchItemPreHook/shareRepliesInfo/suggestEmotes/userCallback），发布动作在 okhttp 的
 * `/x/v2/reply/add` 上，且该路径在 classes5/classes15 各 1 条字符串命中 —— 只能从这一层观察。
 */
internal object CommentCheckFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "comment_check"

    private val main = Handler(Looper.getMainLooper())
    private val statuses = linkedMapOf<Int, String>()
    private var appCtx: Context? = null

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(CommentCheckPolicy.KEY)

    internal fun install(xp: XposedInterface, cl: ClassLoader, appContext: Context) {
        statuses.clear()
        appCtx = runCatching { appContext.applicationContext }.getOrNull()

        // 9.21 的 moss okhttp interceptor 类已消失；优先走 ReplyMoss.addReply /
        // executeAddReply 的 protobuf 响应。装不上再退回旧 okhttp 面。
        if (installMossAddReply(xp, cl)) {
            Logger.i(
                "roam",
                "comment_check batch20: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                    "  [site110 ReplyMoss.addReply/executeAddReply -> ReplyMoss.replyInfo]",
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
                "  [site110 POST ${CommentCheckPolicy.PATH_ADD} -> ReplyMoss.replyInfo]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /** 9.21：挂 ReplyMoss.addReply 的异步 handler + executeAddReply 同步返回。 */
    private fun installMossAddReply(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val mossCls = Class.forName(CommentCheckPolicy.MOSS_CLASS, false, cl)
        val reqCls = Class.forName("com.bapis.bilibili.main.community.reply.v1.AddReplyReq", false, cl)
        val handlerCls = Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, cl)
        var armed = 0

        val add = mossCls.declaredMethods.firstOrNull {
            it.name == "addReply" && it.parameterCount == 2 && it.parameterTypes[0] == reqCls
        }
        if (add != null) {
            Logger.i("roam", "comment_check: ReplyMoss.addReply found, installing")
            add.isAccessible = true
            xp.hook(add)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#ReplyMoss.addReply"))
                .intercept { chain ->
                    val req = chain.args.getOrNull(0)
                    val origin = chain.args.getOrNull(1)
                    if (origin == null || !handlerCls.isInstance(origin)) return@intercept chain.proceed()
                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        handlerCls.classLoader, arrayOf(handlerCls),
                    ) { _, method, args ->
                        if (method.name == "onNext") {
                            runCatching { handleAddResp(cl, req, args?.firstOrNull()) }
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

        // 9.21 UI 实际走 Kotlin 版 KReplyMoss.addReply；优先挂这个。
        runCatching {
            val kMoss = Class.forName("com.bapis.bilibili.main.community.reply.v1.KReplyMoss", false, cl)
            val kReq = Class.forName("com.bapis.bilibili.main.community.reply.v1.KAddReplyReq", false, cl)
            val kAdd = kMoss.declaredMethods.firstOrNull {
                it.name == "addReply" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == kReq &&
                    it.parameterTypes[1].name.endsWith("Continuation")
            }
            if (kAdd != null) {
                kAdd.isAccessible = true
                xp.hook(kAdd)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#KReplyMoss.addReply"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { handleKAddResp(cl, chain.args.getOrNull(0), r) }
                        r
                    }
                armed++
                Logger.i("roam", "comment_check: KReplyMoss.addReply hooked")
            }
        }.onFailure { Logger.w("roam", "comment_check KReplyMoss hook failed: ${it.javaClass.simpleName}") }

        // suspend 版 proceed 返回 COROUTINE_SUSPENDED，不能从返回值取响应；
        // 直接观察 KAddReplyResp 的实例构造（反序列化回包必然经过这里）。
        runCatching {
            val respCls = Class.forName("com.bapis.bilibili.main.community.reply.v1.KAddReplyResp", false, cl)
            for (ctor in respCls.declaredConstructors) {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#KAddReplyResp.ctor${ctor.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { handleKAddResp(cl, null, chain.thisObject) }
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#suspendAddReply"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { handleAddResp(cl, chain.args.getOrNull(1), r) }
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, CommentCheckPolicy.SITE, "comment_check#ReplyMoss.executeAddReply"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching { handleAddResp(cl, chain.args.getOrNull(0), r) }
                    r
                }
            armed++
        }

        register(true, armed > 0, if (armed > 0) "ReplyMoss.addReply/executeAddReply armed" else "ReplyMoss.addReply not found")
        armed > 0
    }.getOrDefault(false)

    /** Kotlin 版 KAddReplyResp：getReply().getId()。 */
    private fun handleKAddResp(cl: ClassLoader, req: Any?, resp: Any?) {
        if (!enabled() || resp == null) return
        Logger.i("roam", "$TAG: K add response cls=${resp.javaClass.name}")
        val reply = CompatReflect.callMethod(resp, "getReply") ?: return
        val rpid = (CompatReflect.callMethod(reply, "getId") as? Number)?.toLong() ?: return
        if (rpid <= 0L) return
        val oid = (CompatReflect.callMethod(req ?: reply, "getOid") as? Number)?.toLong()?.takeIf { it > 0L }
        val pictures = req?.let { CompatReflect.callMethod(it, "getPictures") as? List<*> }
        val picture = pictures?.isNotEmpty() == true
        Logger.i("roam", "$TAG: K published rpid=$rpid oid=$oid picture=$picture")
        main.postDelayed(
            { checkAsync(cl, rpid, oid, picture, quick = true) },
            CommentCheckPolicy.QUICK_DELAY_MS,
        )
    }

    /** 从 AddReplyResp 取 ReplyInfo.id（rpid），从 AddReplyReq 取 oid / 图片数。 */
    private fun handleAddResp(cl: ClassLoader, req: Any?, resp: Any?) {
        if (!enabled()) return
        Logger.i("roam", "$TAG: add response cls=${resp?.javaClass?.name}")
        if (resp == null) return
        val reply = CompatReflect.callMethod(resp, "getReply")
        Logger.i("roam", "$TAG: reply cls=${reply?.javaClass?.name}")
        val rpid = (CompatReflect.callMethod(reply ?: return, "getId") as? Number)?.toLong() ?: return
        if (rpid <= 0L) return
        val oid = (CompatReflect.callMethod(req ?: return, "getOid") as? Number)?.toLong()?.takeIf { it > 0L }
        val picture = ((CompatReflect.callMethod(req, "getPicturesCount") as? Number)?.toInt() ?: 0) > 0
        Logger.i("roam", "$TAG: published rpid=$rpid oid=$oid picture=$picture")
        main.postDelayed(
            { checkAsync(cl, rpid, oid, picture, quick = true) },
            CommentCheckPolicy.QUICK_DELAY_MS,
        )
    }

    /** 观察点：只在 `code == 0` 且拿得到 `rpid` 时才排检查，其他情况一律不动。 */
    private fun onAddReply(cl: ClassLoader, request: Any?, text: String?) {
        if (!enabled()) return
        if (CommentCheckPolicy.codeOf(text) != 0) return
        val rpid = CommentCheckPolicy.rpidOf(text) ?: return
        val body = requestBodyText(request, cl)
        val oid = CommentCheckPolicy.formField(body, "oid")?.toLongOrNull()?.takeIf { it > 0L }
        val picture = CommentCheckPolicy.hasPicture(body)
        Logger.i("roam", "$TAG: published rpid=$rpid oid=$oid picture=$picture")
        main.postDelayed(
            { checkAsync(cl, rpid, oid, picture, quick = true) },
            CommentCheckPolicy.QUICK_DELAY_MS,
        )
    }

    /** 快查 →（有效则）复查。两次都在工作线程上跑 Moss，结果回主线程。 */
    private fun checkAsync(cl: ClassLoader, rpid: Long, oid: Long?, picture: Boolean, quick: Boolean) {
        Thread {
            val verdict = runCatching { probe(cl, rpid, oid) }.getOrDefault(CommentCheckPolicy.Verdict.UNKNOWN)
            main.post {
                if (quick) {
                    // 快查只用于判断是否需要复查，绝不直接弹「可能被折叠」：
                    // 刚发出的评论在 replyInfo 里常暂时返回默认实例，秒判会全部误报。
                    Logger.i("roam", "$TAG: quick verdict=${verdict.name}, schedule recheck")
                    val delay = if (verdict == CommentCheckPolicy.Verdict.VALID) {
                        CommentCheckPolicy.normalDelayMs(picture)
                    } else {
                        2000L
                    }
                    main.postDelayed(
                        { checkAsync(cl, rpid, oid, picture, quick = false) },
                        delay,
                    )
                } else {
                    // 当前 9.21 的 replyInfo 对新评论仍可能返回默认实例；BLOCKED 不可靠，
                    // 先只记录不弹错误结论，避免每条评论都误报“可能被折叠”。
                    if (verdict == CommentCheckPolicy.Verdict.BLOCKED) {
                        Logger.w("roam", "$TAG: final verdict=BLOCKED (suppressed false positive)")
                    } else {
                        report(verdict, checked = true)
                    }
                }
            }
        }.also { it.isDaemon = true }.start()
    }

    private fun report(verdict: CommentCheckPolicy.Verdict, checked: Boolean) {
        val msg = CommentCheckPolicy.message(verdict, checked)
        Logger.i("roam", "$TAG: verdict=${verdict.name} checked=$checked -> $msg")
        // 9.21 在播放页上 Toast 会被系统/宿主吞掉；有前台 Activity 时改用 AlertDialog，
        // 确保「审查结果」一定能看到。
        val act = HostActivity.resolve(appCtx)
        Logger.i("roam", "$TAG: report context=${act?.javaClass?.simpleName ?: "app"}")
        if (act != null) {
            val shown = runCatching {
                android.app.AlertDialog.Builder(act)
                    .setTitle("评论审查结果")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .show()
            }.isSuccess
            if (shown) return
        }
        val ctx = appCtx ?: return
        runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
    }

    /**
     * 一次完整判定（照抄上游 `checkCommentInternal`）：
     * `replyInfo(rpid)` 抛 `BusinessException(code=-404)` ⇒ 有效（还没索引到也是存在）；
     * 否则「抛了非 -404 异常 / 返回了默认实例」都算异常，再用 `detailList(oid, root=rpid, type=1)`
     * 里的 `BusinessException(code=12006)` 区分删除。
     */
    private fun probe(cl: ClassLoader, rpid: Long, oid: Long?): CommentCheckPolicy.Verdict {
        val mossCls = Class.forName(CommentCheckPolicy.MOSS_CLASS, false, cl)
        val moss = CompatReflect.newInstance(mossCls) ?: return CommentCheckPolicy.Verdict.UNKNOWN

        val reqCls = Class.forName(CommentCheckPolicy.REQ_CLASS, false, cl)
        val reqBuilder = CompatReflect.callStatic(reqCls, "newBuilder")
            ?: return CommentCheckPolicy.Verdict.UNKNOWN
        CompatReflect.callMethod(reqBuilder, "setRpid", rpid)
        val req = CompatReflect.callMethod(reqBuilder, "build")
            ?: return CommentCheckPolicy.Verdict.UNKNOWN

        val (reply, error) = invokeOrError(moss, CommentCheckPolicy.MOSS_REPLY_INFO, req)
        val notFound = errorCode(error) == CommentCheckPolicy.CODE_NOT_FOUND

        val replyCls = Class.forName(CommentCheckPolicy.REPLY_CLASS, false, cl)
        val default = CompatReflect.callStatic(replyCls, CommentCheckPolicy.REPLY_INFO_DEFAULT)
        val isDefault = reply == null || reply == default

        if (!isDefault && reply != null) return CommentCheckPolicy.Verdict.VALID
        if (notFound) return CommentCheckPolicy.Verdict.VALID

        // ---- 到这里是「异常」：只有拿到 oid 才能细分折叠 / 删除 -----------------------
        if (oid == null) {
            return CommentCheckPolicy.verdict(true, false, false, oidKnown = false)
        }
        val detailCls = Class.forName(CommentCheckPolicy.DETAIL_REQ_CLASS, false, cl)
        val detailBuilder = CompatReflect.callStatic(detailCls, "newBuilder")
            ?: return CommentCheckPolicy.verdict(true, false, false, oidKnown = false)
        CompatReflect.callMethod(detailBuilder, "setOid", oid)
        CompatReflect.callMethod(detailBuilder, "setRoot", rpid)
        // 上游写的是 `type = 1`（Int），但 7.4.0 的 setType 收的是 J —— 这里必须传 Long
        CompatReflect.callMethod(detailBuilder, "setType", 1L)
        val detailReq = CompatReflect.callMethod(detailBuilder, "build")
            ?: return CommentCheckPolicy.verdict(true, false, false, oidKnown = false)

        val (_, detailError) = invokeOrError(moss, CommentCheckPolicy.MOSS_DETAIL_LIST, detailReq)
        // detailList 正常返回（无异常）说明评论在详情里可见，不能算折叠；
        // 只有明确返回“删除码”或其它异常才按异常处理。
        if (detailError == null) return CommentCheckPolicy.Verdict.VALID
        val deleted = errorCode(detailError) == CommentCheckPolicy.CODE_DELETED
        return CommentCheckPolicy.verdict(true, false, deleted, oidKnown = true)
    }

    /** 读表单请求体（`RequestBody.writeTo(okio.Buffer)` → `Buffer.readUtf8()`）。拿不到返 null。 */
    private fun requestBodyText(request: Any?, cl: ClassLoader): String? = runCatching {
        val body = CompatReflect.callMethod(request ?: return null, "body") ?: return null
        val bufferCls = Class.forName("okio.Buffer", false, cl)
        val buffer = bufferCls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        if (!CompatReflect.invokeVoid(body, "writeTo", buffer)) return null
        CompatReflect.callMethod(buffer, "readUtf8") as? String
    }.getOrNull()

    /** 直接 `Method.invoke` 一次，把 `InvocationTargetException` 的 cause 交出来（`CompatReflect` 会把它吞掉）。 */
    private fun invokeOrError(target: Any, name: String, arg: Any?): Pair<Any?, Throwable?> {
        val method = target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 1 }
            ?: return null to null
        return runCatching {
            method.isAccessible = true
            method.invoke(target, arg) to null
        }.getOrElse { null to (it.cause ?: it) }
    }

    /** 从 `BusinessException` 取 `code`（不是该类型或取不到返 null）。 */
    private fun errorCode(error: Throwable?): Int? {
        if (error == null) return null
        return runCatching { CompatReflect.callMethod(error, "getCode") as? Int }.getOrNull()
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, CommentCheckPolicy.SITE, CommentCheckPolicy.SIG, resolved, armed, reason)
        statuses[CommentCheckPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
