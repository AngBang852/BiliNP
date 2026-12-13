package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **弹幕空降**（2026-12-12 从 `SponsorFeature` 拆出，第二刀）。
 *
 * 链路：`DMMoss.dmSegMobile` 回包里收集弹幕文本 → [DanmakuSkipPolicy] 挑出最可信的时间点
 * → [takeTarget] 在播放开始时跳一次。
 *
 * 为什么挂在 `dmSegMobile` 而不是播放器：那是弹幕**唯一**的入口
 * （`DmPlayerPolicy` 的时间点空降已经证实这个锚点在 7.4.0 上成立），
 * 而且回包里就有 `DanmakuElem.getContent()` —— 不需要再解析渲染层。
 *
 * 拆分边界：本 object 只碰「弹幕回包 → 候选时间点」，不读播放位置、不碰视图树。
 * 唯一的跨模块依赖是 `SponsorFeature.enabled()` 与 `SponsorFeature.lastCid`。
 */
internal object SponsorDanmaku {

    private const val TAG = "sponsor"

    private const val SIG = "sponsor.danmaku_skip(DMMoss.dmSegMobile)"

    /** 每个 cid 已处理过几次弹幕回包（限流用）。 */
    private val collected = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** 每个 cid 最多处理几次弹幕回包。 */
    private const val MAX_REPLIES_PER_CID = 3

    /** 单次最多解析多少条弹幕。 */
    private const val MAX_ELEMS = 300

    private const val DM_ELEM_CLASS = "com.bapis.bilibili.community.service.dm.v1.DanmakuElem"

    /** 装钩：`DMMoss.dmSegMobile(DmSegMobileReq)`。 */
    fun install(xp: XposedInterface, cl: ClassLoader) {
        val method = runCatching {
            Class.forName(PlayerHook.DM_MOSS, false, cl)
                .getDeclaredMethod(PlayerHook.DM_SEG_METHOD, Class.forName(PlayerHook.DM_SEG_REQ, false, cl))
        }.getOrNull()
        if (method == null) {
            Logger.w(TAG, "danmaku skip: $SIG MISSED (dmSegMobile absent)")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 3, SIG))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        if (SponsorFeature.enabled() && Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) {
                            collect(chain.args.firstOrNull(), r)
                        }
                    }.onFailure { Logger.d(TAG, "danmaku collect: ${it.javaClass.simpleName}") }
                    r
                }
            true
        }.getOrElse {
            Logger.e(TAG, "danmaku skip hook failed", it)
            false
        }
        Logger.i(TAG, "danmaku skip armed=$ok")
    }

    /**
     * 从 `dmSegMobile` 的回包与请求里取（cid, 弹幕文本列表）。
     *
     * 两个都可能是 null（宿主降级路径），所以全部 runCatching —— 这是播放路径上的附属动作。
     */
    private fun collect(req: Any?, reply: Any?) {
        if (reply == null) return
        // cid 在**请求**里（DmSegMobileReq.getCid()），回包里没有
        val cid = runCatching {
            req?.javaClass?.getMethod(PlayerHook.DM_REQ_GET_CID)?.invoke(req) as? Long ?: 0L
        }.getOrDefault(0L)
        if (cid <= 0L) return

        // ★★ 2026-11-01 性能修复（用户：「一直正在缓冲、没有数据流量」）。
        //   弹幕是**分页**加载的（每 6 分钟一段），一个长视频会来几十次回包；
        //   每次都反射遍历整个 elems 列表（几百~上千条）取文本，
        //   在主线程上累积起来足以拖死解码/缓冲。
        //
        //   两道闸：
        //   1. **每个 cid 只处理前 3 次回包** —— 空降提示基本都在首屏，够用了；
        //   2. **单次最多取 300 条** —— 再多也不会让「哪个时间点被提到最多」更准。
        val seen = collected[cid] ?: 0
        if (seen >= MAX_REPLIES_PER_CID) return
        collected[cid] = seen + 1
        if (collected.size > 32) collected.keys.firstOrNull()?.let { collected.remove(it) }

        val elems = runCatching {
            reply.javaClass.getMethod(PlayerHook.DM_GET_ELEMS).invoke(reply) as? List<*>
        }.getOrNull() ?: return
        val getContent = runCatching {
            Class.forName(DM_ELEM_CLASS, false, reply.javaClass.classLoader)
                .getMethod(PlayerHook.DM_GET_CONTENT)
        }.getOrNull()
        val contents = ArrayList<String>(minOf(elems.size, MAX_ELEMS))
        for (e in elems) {
            if (contents.size >= MAX_ELEMS) break
            if (e == null) continue
            runCatching { (getContent?.invoke(e) as? String)?.let { contents.add(it) } }
        }
        if (contents.isEmpty()) return
        DanmakuSkipPolicy.remember(cid, contents)
    }

    /**
     * 取一次本 P 的弹幕跳转目标（取走即删）。
     *
     * 只在**第一次 tick** 时问一次：`DanmakuSkipPolicy.take` 本身就是取走即删，
     * 所以这里不用额外的「已处理」标志。
     */
    fun takeTarget(): DanmakuSkipPolicy.Hint? {
        if (!Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) return null
        val cid = SponsorFeature.lastCid
        if (cid <= 0L) return null
        val hint = DanmakuSkipPolicy.take(cid) ?: return null
        Logger.i(TAG, "danmaku skip -> ${DanmakuSkipPolicy.formatTime(hint.toMs)}")
        return hint
    }
}
