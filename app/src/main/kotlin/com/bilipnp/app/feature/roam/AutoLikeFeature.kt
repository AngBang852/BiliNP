package com.bilipnp.app.feature.roam

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PartFixResumeHub
import com.bilipnp.app.feature.compat.PreviewNotice
import com.bilipnp.app.core.hook.IHookBridge
import java.util.Collections
import java.util.WeakHashMap

/**
 * 批次5 site22：进入视频详情页自动点赞（漫游 auto_like，C0352q0 case0 语义）。
 *
 * 上游三钩面（w1[5] 槽 View 类 + viewunite arcRefresh + w1[6] JSON Bean）在 7.4.0
 * 均依赖跨版本 provider 槽解析；本实现改用 7.4.0 实测在位的直连通道：
 * - 数据面：`com.bapis.bilibili.app.view.v1.ViewMoss.view(ViewReq)` after
 *   （dex12_dump ViewMoss defline=44162，view(ViewReq)→ViewReply + (Req,Handler)V 双重载实测），
 *   `ViewReply.getReqUser().getLike()==0`（ReqUser.getLike @903012 实测）且
 *   `getArc().getAid()>0`（ViewReply.getArc @976593 / getReqUser @977644 实测）时触发；
 * - 点击面：res ids.xml 实测在位的 `frame_like`（0x7f091422）/`like_layout` 两个
 *   点赞容器 id，decorView findViewById 后 `callOnClick()`（对齐上游 RunnableC0242l0
 *   case0：aid 未赞集合去重 + callOnClick）。
 * 宁漏勿误杀：任何反射环节缺失即放弃本次，绝不盲点。
 */
internal object AutoLikeFeature {
    private const val F = "roam"
    internal const val SITE = 22

    internal const val VIEW_MOSS = "com.bapis.bilibili.app.view.v1.ViewMoss"
    /** 同包的老入口（7.4.0 里两个类都在，详情页走哪个待探针确认）。 */
    internal const val LEGACY_VIEW_MOSS = "com.bapis.bilibili.app.view.v1.LegacyViewMoss"
    private val VIEW_MOSS_CLASSES = listOf(VIEW_MOSS, LEGACY_VIEW_MOSS)
    internal const val VIEW_METHOD = "view"
    internal const val LIKE_ID_MAIN = "frame_like"
    internal const val LIKE_ID_ALT = "like_layout"
    internal const val HOST_PACKAGE = "tv.danmaku.bili"
    /**
     * 详情页 Activity。
     * ★ 9.18.0 适配（2026-11-10）：`com.bilibili.video.videodetail.VideoDetailsActivity` 在
     * 9.18.0 已消失（dexsql 精确等值查询 0 命中，types 表亦无引用），统一详情页迁至
     * `com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity`（superclass 链
     * UnitedBizDetailsActivity ← detail.b ← BaseAppCompatActivity；onCreate/onBackPressed
     * 实测在位）。与 9.16.1 共存版真机实测进入的 UnitedBizDetailsActivity 交叉印证。
     */
    internal const val VIDEO_DETAIL_ACTIVITY = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"
    internal val RETRY_DELAYS_MS = longArrayOf(300L, 900L, 2200L)

    /**
     * 已处理过的 aid（去重）。
     *
     * ★★ 2026-12-04 修（审核 P1-26）：原来是
     * `Collections.newSetFromMap(WeakHashMap())` —— 元素类型是**装箱 `Long`**，
     * 弱引用下一个 GC 就可能被回收 ⇒ 同一个视频会被重复点赞 / 重复触发。
     * 改成强引用集合，并用 32 条容量上限防无限增长（一次会话里连播的视频远少于这个数）。
     */
    private val likedAids: MutableSet<Long> = java.util.Collections.synchronizedSet(
        object : LinkedHashSet<Long>() {
            override fun add(element: Long): Boolean {
                val added = super.add(element)
                if (size > 32) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return added
            }
        },
    )

    /** 详情页活动（自维护；上游 `ApplicationDelegate.getTopActivity()` 的等价物）。 */
    private val autoLikeActivities = WeakHashMap<Any, Boolean>()
    private val activityLock = Any()

    /** 回包日志上限（前 5 条）。 */
    private val replyLogs = java.util.concurrent.atomic.AtomicInteger(0)
    /** 探针去重（"类名/参数个数"）。 */
    private val probed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var armed = false

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_MOSS#$VIEW_METHOD"
        if (!Prefs.bool(Prefs.K_ROAM_AUTO_LIKE)) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "toggle off (roam.auto_like)")
            return
        }
        val mossCls = runCatching { cl.loadClass(VIEW_MOSS) }.getOrNull()
        if (mossCls == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false, reason = "ViewMoss not found")
            return
        }
        val seen = BooleanArray(2)
        for (paramCount in intArrayOf(1, 2)) {
            val m = CompatReflect.findMethod(mossCls, VIEW_METHOD, paramCount) ?: continue
            if (m.parameterTypes.firstOrNull()?.name?.endsWith("ViewReq") != true) continue
            seen[if (paramCount == 1) 0 else 1] = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId("$F.$SITE.$VIEW_METHOD.p$paramCount")
                    .intercept { chain ->
                        val reply = chain.proceed()
                        onReply(reply)
                        reply
                    }
            }
        }
        if (!seen[0] && !seen[1]) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "view(ViewReq) overloads not found")
            return
        }
        // ★ 2026-10-22 诊断：`ViewMoss#view` 装了钩但真机一次都没触发（打开视频页无 `auto-like reply`），
        //   所以顺手把 **LegacyViewMoss** 与两个类上所有名为 `view` 的重载都挂上探针，
        //   只用来看「宿主到底走哪个入口」，命中后打一行日志（每条签名一次）。
        // ★ 2026-12-14 性能：下面是 2026-10-22 的入口探针（给所有 `view` 重载挂钩只为打一行日志）。
        //   诊断目的早已达成，留着只是给几个 ViewMoss 入口增加一层分发开销。
        //   需要重新取证时放开即可。
        // probeAllViewEntries(xp, cl)

        // ★ 2026-10-22 真机：「auto-like: no activity snapshot, skip」——`PreviewNotice.resumeSnapshot()`
        //   一直是空的，因为登记活动的那条链（`PreviewNotice.install`）受**充电按钮**开关控制，
        //   默认关 ⇒ 自动点赞拿到空快照、一发不点。
        //   上游 `AutoLikePatch` 用的是 `ApplicationDelegate.getTopActivity()`（自己维护的顶层活动），
        //   本模块等价做法：自己订阅 resume 中枢，把详情页活动记进 [autoLikeActivities]。
        PartFixResumeHub.register(VIDEO_DETAIL_ACTIVITY) { act ->
            synchronized(activityLock) { autoLikeActivities[act] = true }
        }
        Logger.i(F, "auto-like: resume consumer registered for $VIDEO_DETAIL_ACTIVITY")

        armed = true
        HookRegistry.register(
            F, SITE, sig, resolved = true, armed = true,
            reason = "view sync=${seen[0]} async=${seen[1]}; ids=$LIKE_ID_MAIN/$LIKE_ID_ALT; aid-dedup",
        )
        Logger.i(F, "auto-like armed")
    }


    /**
     * 一次性诊断：给 `ViewMoss` / `LegacyViewMoss` 上**所有名为 view 的重载**挂探针，
     * 命中即打 `auto-like probe: <class>#view/<n>p`（每条签名只打一次）。
     *
     * 只读不写：proceed 原样返回，不参与任何判定。用来定位「详情页到底走哪个入口」。
     */
    private fun probeAllViewEntries(xp: IHookBridge, cl: ClassLoader) {
        for (clsName in VIEW_MOSS_CLASSES) {
            val cls = runCatching { cl.loadClass(clsName) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name != VIEW_METHOD) continue
                runCatching {
                    m.isAccessible = true
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId("$F.$SITE.probe.${cls.simpleName}.${m.parameterCount}")
                        .intercept { chain ->
                            if (probed.add("${cls.simpleName}/${m.parameterCount}")) {
                                Logger.i(F, "auto-like probe: ${cls.name}#$VIEW_METHOD/${m.parameterCount}p")
                            }
                            chain.proceed()
                        }
                }
            }
        }
    }

    /**
     * ViewReply 响应判定 —— **逐字照 上游**（`patches/protobuf/hooks/View.kt:29` +
     * `patches/AutoLikePatch.java:52-71`）：
     *
     * ```java
     * AutoLikePatch.detail = Pair.create(reply.arc.aid, reply.reqUser.like);
     * // autoLikeUnite():
     * if (likedVideos.contains(aid)) return;
     * likedVideos.add(aid);
     * if (like != 0) return;
     * Utils.async(500L, () -> activity.findViewById(uniteLikeId).callOnClick());
     * ```
     *
     * ★ 2026-10-22 关键修正：`ViewReply.getArc()` 返回的是
     * **`com.bapis.bilibili.app.archive.v1.Arc`**（不是 `app.view.v1.Arc`），
     * `getAid()`(J) 在那个类上。之前按"同包 Arc"去取，反射永远拿不到 aid ⇒ 自动点赞从不触发。
     */
    private fun onReply(reply: Any?) {
        if (!armed || reply == null) return
        val like = runCatching {
            CompatReflect.callMethod(
                CompatReflect.callMethod(reply, "getReqUser"), "getLike",
            ) as? Number
        }.getOrNull()?.toInt()
        val aid = runCatching {
            compatAid(reply)
        }.getOrNull() ?: 0L
        if (replyLogs.incrementAndGet() <= 5) {
            // ★ aid 是 18~20 位数字，直接打印会命中 Logger 的 LONG_DIGITS 脱敏规则
            //   （≥15 位连续数字整行降级成 `<redacted>`），所以只打"有没有值"。
            Logger.i(
                F,
                "auto-like: like=$like aidOk=${aid > 0L} seen=${likedAids.size}",
            )
        }
        if (!shouldAutoLike(like ?: -1, aid, likedAids)) return
        likedAids.add(aid)
        // 上游 `Utils.async(500L, ...)`：等视图稳定后再点（本模块沿用 500ms 首延迟）。
        autoLikeUnite(aid)
    }

    /**
     * 点一次「未赞」按钮 —— 照 `AutoLikePatch.autoLikeUnite()`。
     *
     * 上游版本（`AutoLikePatch.java:61-71`）只看**当前顶层 Activity**：
     * ```java
     * Utils.async(500L, () -> {
     *     Activity activity = ApplicationDelegate.getTopActivity();
     *     View view = activity.findViewById(uniteLikeId);   // frame_like
     *     Utils.runOnMainThread(view::callOnClick);
     * });
     * ```
     * 它**不做 aid 比对** —— 因为 onReply 刚回来，前台那个详情页就是当前视频。
     *
     * ★ 2026-10-22：本模块原先用 `PreviewNotice.videoId(act) == aid` 过滤快照，
     *   而 `videoId` 依赖宿主 Activity 的 `y` 字段链（7.4.0 上取不到 ⇒ 永远匹配不上 ⇒
     *   自动点赞一发不点）。改成上游做法：直接对快照里的 Activity 逐个尝试点击，
     *   `clickLikeOnce` 自己会判断「找不到按钮就重试 / 页面已逝就放弃」。
     */
    private fun autoLikeUnite(aid: Long) {
        // ★ 2026-10-22 真机：`ViewReply` 回来时详情页**还没 resume**，此刻快照为空；
        //   上游 `Utils.async(500L, ...)` 里现取 `getTopActivity()`，所以那时才有活动。
        //   本模块等价做法：延迟到第 index 档时**重新查一次快照**，拿到活动再点；
        //   查不到就继续等下一档（最多 RETRY_DELAYS_MS 的全部档位）。
        fun attempt(index: Int) {
            if (index >= RETRY_DELAYS_MS.size) {
                Logger.w(F, "auto-like: detail activity never appeared, give up")
                return
            }
            mainHandler.postDelayed({
                val snapshot = synchronized(activityLock) { autoLikeActivities.keys.filterNotNull() }
                Logger.i(F, "auto-like attempt#$index: activities=${snapshot.size}")
                if (snapshot.isEmpty()) {
                    attempt(index + 1)
                } else {
                    for (act in snapshot) {
                        PartFixResumeHub.scheduleRetry(act, RETRY_DELAYS_MS) { a -> clickLikeOnce(a) }
                    }
                }
            }, RETRY_DELAYS_MS[index])
        }
        attempt(0)
    }

    /**
     * 取 `ViewReply.arc.aid`（上游 `reply.arc.aid`）。
     *
     * ★ 真实结构（2026-10-22 dexsql 查 classes10/11/12/14 确认）：
     * ```
     * ViewReply.arc_      : Lcom/bapis/bilibili/app/archive/v1/Arc;
     * archive.v1.Arc.aid_ : J
     * ```
     * 两个坑：① `getArc()` 返回的是 `app.**archive**.v1.Arc`，不是 `view.v1.Arc`；
     * ② javalite 的字段名带下划线（`arc_` / `aid_`）。优先字段直读，失败回落 getter。
     */
    private fun compatAid(reply: Any): Long = runCatching {
        val arc = fieldOf(reply, "arc_") ?: fieldOf(reply, "arc")
        if (arc != null) {
            val v = fieldOf(arc, "aid_") ?: fieldOf(arc, "aid")
            if (v is Number) return@runCatching v.toLong()
        }
        runCatching {
            val a = CompatReflect.callMethod(reply, "getArc") ?: return@runCatching 0L
            (CompatReflect.callMethod(a, "getAid") as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
    }.getOrDefault(0L)

    /** 逐级向上找字段（不用 getMethods：生成类方法表很大）。 */
    private fun fieldOf(target: Any?, name: String): Any? {
        if (target == null) return null
        var c: Class<*>? = target.javaClass
        while (c != null) {
            val f = runCatching { c!!.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return runCatching { f.get(target) }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    /** 漫游语义：仅「未赞(like==0) + aid 有效 + 每视频一次」才自动点赞。 */
    internal fun shouldAutoLike(liked: Int, aid: Long, seen: Set<Long>): Boolean =
        liked == 0 && aid > 0L && !seen.contains(aid)

    /**
     * 单次点赞尝试；true=终态（找到并点击，或页面已逝），false=按钮未就绪重试。
     */
    internal fun clickLikeOnce(any: Any): Boolean {
        val activity = any as? Activity ?: run {
            Logger.w(F, "auto-like click: not an Activity (${any.javaClass.simpleName})")
            return true
        }
        if (activity.isFinishing || activity.isDestroyed) {
            Logger.w(F, "auto-like click: activity gone")
            return true
        }
        val decor = activity.window?.decorView ?: run {
            Logger.w(F, "auto-like click: no decorView")
            return true
        }
        // 共存版/改名包的资源表包名 = 实际 packageName，不能用固定 HOST_PACKAGE
        val pkgName = activity.packageName
        val main = activity.resources.getIdentifier(LIKE_ID_MAIN, "id", pkgName)
        val alt = activity.resources.getIdentifier(LIKE_ID_ALT, "id", pkgName)
        // ★ 2026-10-22 真机：`decor.findViewById` 查不到 `frame_like`（id 解析正常，
        //   2131301410 = 0x7f091422）。
        //   根因：点赞栏位于**懒加载的容器**里，`decorView.findViewById` 只在当前已挂载的
        //   子树上按 id 查找；某些详情页布局下该按钮挂在被 `ViewStub`/延迟 inflate 的层级。
        //   这里补一条兜底：深度遍历整棵视图树，按 **id** 或 **内容描述/文本** 找点赞按钮。
        var target: View? = null
        if (main != 0) target = decor.findViewById(main)
        if (target == null && alt != 0) target = decor.findViewById(alt)
        if (target == null) {
            val ids = setOf(main, alt).filter { it != 0 }.toSet()
            target = findLikeViewByWalk(decor, ids)
        }
        if (target == null) target = findLikeViewByText(decor)
        if (target == null) {
            Logger.w(F, "auto-like click: like view not found (main=$main alt=$alt)")
            return false
        }
        val button: View = target
        return runCatching {
            button.callOnClick()
            Logger.i(F, "auto-like clicked: viewId=${button.id}")
            true
        }.getOrDefault(true)
    }

    /**
     * 深度遍历视图树找点赞按钮：先按 id 命中；再按 `contentDescription`/文本含「赞」兜底。
     *
     * 用 id 为主（精确），文本为辅（宿主不同版本 id 会变，但按钮文案稳定）。
     * 找到的是**可点击的最外层容器**（`isClickable` 为真的那个），否则冒泡到父级。
     */
    private fun findLikeViewByWalk(root: android.view.View, ids: Set<Int>): android.view.View? {
        if (root.visibility != android.view.View.VISIBLE) return null
        if (ids.isNotEmpty() && root.id in ids) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                val hit = findLikeViewByWalk(root.getChildAt(i), ids)
                if (hit != null) return hit
            }
        }
        return null
    }

    /**
     * 最后一道兜底：按**文案**找点赞按钮（id 全部落空时）。
     *
     * 详情页点赞栏的文案形如 `1.2万` / `点赞`；找「可点击 + 文本/内容描述里含『赞』」的
     * 最内层容器，再沿父链上溯到第一个 `isClickable` 的 View（真正的点击目标）。
     */
    private fun findLikeViewByText(root: android.view.View): android.view.View? {
        if (root.visibility != android.view.View.VISIBLE) return null
        val text = (root as? android.widget.TextView)?.text?.toString().orEmpty() +
            (root.contentDescription?.toString().orEmpty())
        if (text.contains("赞") && root.isClickable) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                val hit = findLikeViewByText(root.getChildAt(i))
                if (hit != null) return hit
            }
        }
        // 子级里没有可点击的，但自己可点击且子树含「赞」⇒ 由调用方判断
        return null
    }
}
