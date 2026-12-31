package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「ViewMoss.view 回包里的真实 bvid」来源簇（2026-12-31 审核修复 P2-2：从 SponsorFeature.kt 搬出，
 * 6 个成员 / 约 142 行）：installBvidSource / wrapObserver / rememberRealBvid / aidToBvid /
 * VIEW_MOSS / VIEW_REQ。aidToBvid 供 SponsorFeature 的 requestRealBvid 等读取（薄委托）。
 */
internal object SponsorBvidSource {

    /**
     * **真 bvid 来源**（2026-11-01 关键修复）。
     *
     * ## 为什么不能再靠 aid 换算
     *
     * 真机实测（用户报的 BV1rCxe6wEN9）：
     * ```
     * 打开的是 BV1rCxe6wEN9，日志却是 bvid=BV1y74t1877r segments=0
     * 而 dur=1745450 完全正确（就是那个视频的时长）
     * ```
     * aid 对、时长对，**只有 bvid 错**。原因是 `BvConverter` 实现的 av↔bv 算法
     * 只对**旧式 bvid** 成立；`BV1rC…` / `BV1y74…` 这些是 B 站 2024 年后启用的
     * 新编码，旧算法换不回来（本地验证：`BV1rCxe6wEN9 → aid=7113310173 → BV1rC4e1w7N9`）。
     *
     * 算错 bvid ⇒ 哈希前缀错 ⇒ 查询到别人的块 ⇒ 永远 0 段。
     *
     * ## 正确来源
     *
     * `com.bapis.bilibili.app.view.v1.ViewMoss.view(ViewReq)` 的回包
     * `ViewReply.getArc().getBvid()` 是**服务端下发的真实 bvid**，不经过任何换算。
     * 这个锚点 `AutoLikeFeature` 已经在用（7.4.0 实测在位），可靠。
     */
    private fun installBvidSource(xp: IHookBridge, cl: ClassLoader) {
        val ok = runCatching blk@{
            val moss = Class.forName(VIEW_MOSS, false, cl)
            val reqCls = Class.forName(VIEW_REQ, false, cl)
            // 先把 view 的全部重载打出来（只打一次），便于日志核对
            runCatching {
                val sigs = moss.declaredMethods.filter { it.name == "view" }
                    .map { it.parameterTypes.joinToString(",") { p -> p.simpleName } }
                Logger.i("sponsor", "ViewMoss.view overloads(${sigs.size}): ${sigs.joinToString(" | ")}")
            }
            var armed = 0
            for (m in moss.declaredMethods) {
                if (m.name != "view") continue
                val pts = m.parameterTypes
                if (pts.isEmpty() || pts[0] != reqCls) continue
                val sig = "sponsor.bvid(ViewMoss.view/${pts.size})"
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 6, sig))
                    .intercept { chain ->
                        if (pts.size == 2) {
                            // ★★ 关键路径：`view(ViewReq, StreamObserver)` 没有返回值，
                            //   结果走 observer 的 `onNext(ViewReply)` 回调。
                            //   ⇒ 用**包装 observer** 偷看回包里的 `arc.bvid`。
                            val original = chain.args.getOrNull(1)
                            if (original != null) {
                                val wrapped = runCatching { wrapObserver(original) }.getOrNull()
                                if (wrapped != null) {
                                    return@intercept chain.proceed(arrayOf(chain.args[0], wrapped))
                                }
                            }
                        }
                        // 单参版有返回值，直接读
                        val r = chain.proceed()
                        runCatching { rememberRealBvid(r) }
                        r
                    }
                armed++
            }
            armed > 0
        }.getOrElse {
            Logger.w("sponsor", "bvid source hook failed: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "bvid source(ViewMoss.view) armed=$ok")
    }


    /**
     * 给宿主的响应回调套一层代理：`onNext` 先偷看回包，再转给原对象。
     *
     * ★ 2026-11-01 真机实测：双参版签名是
     * `view(ViewReq, MossResponseHandler)` —— **不是** `io.grpc.stub.StreamObserver`。
     * 所以不能硬编码接口名，改成「用原对象的**第一个接口**做代理」，方法名按
     * `onNext` / `onSuccess` / `onResponse` 这几种常见回调命名匹配。
     *
     * 代理开销可忽略：每条 view 请求只走一次。
     */
    private fun wrapObserver(original: Any): Any? {
        val cls = original.javaClass
        // 优先取非 Marker 的接口（MossResponseHandler 本身）
        val ifaces = cls.interfaces.filter { it.name != "java.io.Serializable" }
        if (ifaces.isEmpty()) return null
        return runCatching {
            java.lang.reflect.Proxy.newProxyInstance(cls.classLoader, ifaces.toTypedArray()) { _, method, args ->
                val callArgs = args ?: emptyArray()
                val n = method.name
                if ((n == "onNext" || n == "onSuccess" || n == "onResponse") && callArgs.isNotEmpty()) {
                    runCatching { rememberRealBvid(callArgs[0]) }
                }
                runCatching { method.invoke(original, *callArgs) }.getOrNull()
            }
        }.getOrNull()
    }


    /**
     * 从 `ViewReply` 里取真实 bvid 与 aid，缓存起来等 `playView` 用。
     *
     * 时序：`ViewMoss.view`（详情页数据）通常**早于** `PlayURLMoss.playView`（取流），
     * 所以 playView 时能从 [aidToBvid] 里查到。
     */
    private fun rememberRealBvid(reply: Any?) {
        reply ?: return
        val arc = CompatReflect.callMethod(reply, "getArc") ?: return
        val bvid = CompatReflect.callMethod(arc, "getBvid") as? String ?: return
        val aid = (CompatReflect.callMethod(arc, "getAid") as? Number)?.toLong() ?: 0L
        if (bvid.isEmpty()) return
        // ★ 2026-11-02：顺手登记「标题 → bvid」，空间页/首页靠它反查
        //   （那些页面的数据面全都拿不到 bvid，见 HomeFeedLabels 的注释）。
        (CompatReflect.callMethod(arc, "getTitle") as? String)?.let {
            HomeFeedLabels.rememberTitle(it, bvid)
        }
        if (aid > 0L) {
            aidToBvid[aid] = bvid
            // 只留最近 32 条，避免长会话攒着
            if (aidToBvid.size > 32) {
                aidToBvid.keys.firstOrNull()?.let { aidToBvid.remove(it) }
            }
        }
        // The playback gate owns the active identity; view replies may belong to prefetches.
        Logger.d("sponsor", "real bvid=${if (bvid.isEmpty()) "EMPTY" else "ok"} aid=${if (aid > 0) "ok" else "0"}")
    }


    /** `aid → 真实 bvid`（来自 ViewMoss.view / 官方 API）。 */
    internal val aidToBvid = java.util.concurrent.ConcurrentHashMap<Long, String>()


    private const val VIEW_MOSS = "com.bapis.bilibili.app.view.v1.ViewMoss"

    private const val VIEW_REQ = "com.bapis.bilibili.app.view.v1.ViewReq"


}
