package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.ui.nativeui.NoticeDialog
import java.lang.ref.WeakReference

/**
 * 「长按自由复制 / 剪贴板汇聚点」子系统（2026-12-31 审核修复 P2-2：从 CopyGuardFeature.kt 搬出，
 * 60 个成员 / 约 810 行；引用闭包 outbound 为空）。
 *
 * 内容：installClipboardHook（ClipboardManager.setPrimaryClip 汇聚点）、installTextLongPressHook /
 * installActivityLongPressHook（长按手势 + 状态字段 lp*）、scheduleFallbackDialog / scheduleLedgerExpiry、
 * showFreeCopy / freeCopyDialog / selectedText / clipboardText / writeClipboard、findTextViewAt /
 * findTextByAccessibility / findViewByClassPrefix / walkNodeForText、isSelfClip / isSelfContext /
 * isHomeFeed / hostPopupAppeared、frames / topFrames / windowCount(+缓存)、markLongPress /
 * consumeLongPress / longPressAgeMs / lastLongPressAt / lastSwallowAt / recentActivity 等。
 * 原 CopyGuardFeature 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object CopyGuardCopy {

    internal const val F = HookRegistry.FEATURE_ROAM

    /** 站点号：site26 已被 JsonHookFeature（AccountMine.mine_dims）占用。 */
    internal const val SITE_CLIPBOARD = 27

    /** 通用 TextView 长按入口（评论/简介/标题/动态正文都走 TextView.performLongClick）。 */
    internal const val SITE_TEXT_LONG_PRESS = 146

    /** Activity 触摸层长按兜底（宿主自己消费长按、没有 OnLongClickListener 的 TextView）。 */
    internal const val SITE_TOUCH_LONG_PRESS = 147

    /** 9.21 评论3（comment3）holder 的三个长按 listener（tuu/vuu/muu）。 */

    internal const val SIG_TEXT_LONG_PRESS = "roam.copy_guard(View.performLongClick on TextView)"
    internal const val SIG_TOUCH_LONG_PRESS = "roam.copy_guard(Activity.dispatchTouchEvent long-press)"

    internal const val SIG_CLIPBOARD = "roam.copy_guard(ClipboardManager.setPrimaryClip)"

    /**
     * 剪贴板写入点的调用栈取证开关（2026-12-04）。
     *
     * 为什么需要：9.21 的评论区已经迁到 Compose（`kntr.common.comment`）+
     * `comment3`，动态详情页正文也不再是 `bplus.followingcard`。原来那张
     * 7.4.0 指令级实测的 [CopyGuardPolicy.LONG_PRESS_PREFIXES] 表在 9.21 上大面积
     * 失配，site27 只能把来源判成 UNKNOWN → 放行 → 用户看到「点复制直接复制」。
     *
     * 打开后每次剪贴板写入都记一行 `clip frames=...`（栈帧类名，脱敏通道已过滤
     * 数字/URL/凭据），用来把 9.21 的真实来源类补进判定表。类名不是用户内容，
     * 但行数少（复制是低频动作），常开也不吵。
     */
    private const val DIAG_CLIP_STACK = true

    /** 诊断栈深度：够看清宿主调用方，又不至于刷屏。 */
    private const val DIAG_STACK_DEPTH = 12

    /** `android.R.id.copy`（API 11+ 稳定值 16908321）。 */

    /** 自由复制框「复制全部」写入剪贴板的 label —— 作为自噬信号（非栈判定，F1 修正）。 */
    internal const val SELF_CLIP_LABEL = "bilipnp-free-copy"

    /** 只用于"当前 Activity"的弱引用；不做任何强持有。 */
    @Volatile
    internal var recentActivity: WeakReference<Activity>? = null

    /** 当前自由复制框；用 `isShowing` 判断，避免系统强制 dismiss 后布尔标记卡死。 */
    @Volatile internal var freeCopyDialog: Dialog? = null

    /**
     * 最近一次**长按动作**的时间戳（`SystemClock.elapsedRealtime()`），0 = 本次会话还没有。
     *
     * 这是「不依赖混淆类名」的判定信号（2026-12-04）：9.21 评论区迁到 Compose、
     * 动态详情页正文也是 Compose，宿主菜单里的「复制」由通用分享复制处理器发起，
     * 类名表必然漂移。改记「长按发生过没有」：长按后 10 秒内的剪贴板写入就是长按派生的。
     *
     * 取 `elapsedRealtime` 而不是 `currentTimeMillis`：用户改系统时间不会让窗口失效。
     */
    @Volatile private var lastLongPressAt = 0L

    /** 记录一次已确认的长按动作（在 `ACTION_UP` 确认后调用）。 */
    internal fun markLongPress() {
        lastLongPressAt = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * 距最近一次长按的毫秒数；没有记录时返回 -1（= 不在窗口内）。
     *
     * 两种情形都算「长按刚发生」：
     * 1. 长按已在 `ACTION_UP` 确认过 → 用 [lastLongPressAt] 算真实间隔；
     * 2. **手指还按着**、已超过系统长按时长、且没有滑走 → 返回 0。
     *
     * 第 2 条是关键：Compose / 宿主手势层在**按住到点的那一刻**就执行复制
     * （不等抬手），此时 `ACTION_UP` 还没来。若只认第 1 条，动态详情页
     * 「长按 → 直接复制全部」永远赶不上。
     */
    internal fun longPressAgeMs(): Long {
        val at = lastLongPressAt
        if (at > 0L) return android.os.SystemClock.elapsedRealtime() - at
        if (lpActive && !lpMoved && lpDownAt > 0L) {
            val held = android.os.SystemClock.elapsedRealtime() - lpDownAt
            // 给 60ms 容差：宿主的长按回调与我们的判定同一把尺子，但触发顺序可能差一帧。
            if (held >= lpTimeoutMs - 60L) return 0L
        }
        return -1L
    }

    /** 这次长按意图已经被本模块消费（弹过框 / 吞过写入），清掉标记避免连锁误判。 */
    internal fun consumeLongPress() {
        lastLongPressAt = 0L
    }

    /**
     * 剪贴板写入序号（每次进 [installClipboardHook] 的拦截器都 +1）。
     *
     * 用途：判断「某次短按有没有真的产生复制」。长按之后如果用户只是点了别处
     * （没点菜单里的「复制」），这次短按不会产生剪贴板写入 → 记账应该作废，
     * 否则 10 秒窗口内任何一次复制都会被当成「长按派生」而弹框（误伤）。
     */
    private val clipWriteSeq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * 短按收尾：延迟 [STALE_LEDGER_MS] 检查，这段时间内没有剪贴板写入就作废长按记账。
     *
     * 为什么要延迟：9.21 的「复制」处理器（`kntr.common.share...`）在协程里执行，
     * 剪贴板写入可能发生在触摸事件返回之后；立刻判断会把正常的「长按 → 点复制」漏掉。
     *
     * 为什么要带 [ledgerAtTap]：一次**旧**短按的延迟检查可能在**新**长按之后才执行，
     * 若不比对账本版本，就会把刚记下的新长按误清掉（用户表现为「有时灵有时不灵」）。
     *
     * @param seqAtTap 按下瞬间的剪贴板写入序号
     * @param ledgerAtTap 按下瞬间的长按记账值（`lastLongPressAt`）
     */
    private fun scheduleLedgerExpiry(seqAtTap: Long, ledgerAtTap: Long) {
        Handler(Looper.getMainLooper()).postDelayed({
            if (clipWriteSeq.get() == seqAtTap && lastLongPressAt == ledgerAtTap) {
                consumeLongPress()
            }
        }, STALE_LEDGER_MS)
    }

    /** 短按后多久没有剪贴板写入就认为「长按记账已失效」。 */
    private const val STALE_LEDGER_MS = 900L

    /**
     * 「刚吞掉一次复制」的时间戳（`elapsedRealtime`），供 Toast 抑制使用。
     *
     * 只在 [installClipboardHook] 真的吞掉写入时刷新；[TOAST_SUPPRESS_WINDOW_MS] 内
     * 文案含「复制」的 Toast 会被拦下 —— 宿主的「复制成功」提示与我们的自由复制框
     * 说的是两件事，留着会让用户以为复制已经完成了。
     */
    @Volatile internal var lastSwallowAt = 0L

    /** 吞掉复制后多久内的「复制」类 Toast 视为伴生提示。 */

    /** 单开关：长按自由复制（默认关，BLOCKER-3：装上即无行为变化）。 */
    internal fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_COMMENT_COPY_ENHANCE)

    /**
     * 供 [SpaceJsonFeature] 判定是否要为了「空间页昵称/签名缓存」而装 okhttp 钩子。
     *
     * 空间页是纯 Compose，长按取不到文本（真机实证），只能从接口响应里拿
     * 昵称/签名（见 [SpaceIdentity]）。开关关着就不必多挂一条钩子。
     */

    internal fun installClipboardHook(xp: IHookBridge) {
        val method = runCatching {
            ClipboardManager::class.java.getDeclaredMethod("setPrimaryClip", ClipData::class.java)
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(
                F, SITE_CLIPBOARD, SIG_CLIPBOARD, resolved = false, armed = false,
                reason = "ClipboardManager#setPrimaryClip(ClipData) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_CLIPBOARD, SIG_CLIPBOARD))
                .intercept { chain ->
                    val clip = chain.args.getOrNull(0) as? ClipData
                    clipWriteSeq.incrementAndGet()
                    // 自噬信号（F1 修正）：本模块自己写的剪贴板（label = bilipnp-free-copy）直接放行，
                    // 不走 classify/decide —— 栈判自噬已废弃（拦截器 lambda 恒在栈里 → 恒 SELF → 恒放行 → 功能失效）。
                    if (isSelfClip(clip)) return@intercept chain.proceed()
                    val text = clipboardText(clip)
                    val stack = frames()
                    val origin = CopyGuardPolicy.classify(stack)
                    val age = longPressAgeMs()
                    if (DIAG_CLIP_STACK) {
                        Logger.d(
                            "roam",
                            "copy_guard clip origin=$origin ageMs=$age frames=${topFrames(stack)}",
                        )
                    }
                    val decision = CopyGuardPolicy.decideWithLongPress(
                        enabled = enabled(),
                        origin = origin,
                        text = text,
                        longPressAgeMs = age,
                    )
                    when {
                        decision.swallow -> {
                            Logger.d("roam", "copy_guard clipboard ${CopyGuardPolicy.describe(origin, decision)}")
                            consumeLongPress()
                            lastSwallowAt = android.os.SystemClock.elapsedRealtime()
                            if (decision.showDialog) showFreeCopy(host = null, text = text.orEmpty())
                            null // 不 proceed = 本次写入不落剪贴板
                        }
                        else -> {
                            if (decision.showDialog) {
                                Logger.d("roam", "copy_guard clipboard ${CopyGuardPolicy.describe(origin, decision)}")
                                showFreeCopy(host = null, text = text.orEmpty())
                            }
                            chain.proceed()
                        }
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard clipboard hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_CLIPBOARD, SIG_CLIPBOARD, resolved = true, armed = armed,
            reason = if (armed) "clipboard sink guarded (single free-copy switch)"
            else "hook() rejected by framework",
        )
    }

    // site28


    /**
     * 是否位于首页信息流（`PegasusTintRecyclerView`）。
     *
     * 首页卡片的标题 / UP 名也是 `TextView`，长按会误触发「自由复制」框；
     * 11 明确「首页不应该弹」。评论、简介、动态正文都不在这个容器里，不受影响。
     */
    private fun isHomeFeed(view: View): Boolean {
        var node: View? = view
        var depth = 0
        while (node != null && depth < 32) {
            if (node.javaClass.name.contains("PegasusTintRecyclerView")) return true
            node = node.parent as? View
            depth++
        }
        return false
    }

    internal fun installTextLongPressHook(xp: IHookBridge) {        val sig = SIG_TEXT_LONG_PRESS
        val m = runCatching { View::class.java.getDeclaredMethod("performLongClick") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE_TEXT_LONG_PRESS, sig, false, false,
                "View#performLongClick() not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TEXT_LONG_PRESS, sig))
                .intercept { chain ->
                    if (!enabled() || freeCopyDialog?.isShowing == true) return@intercept chain.proceed()
                    val view = chain.thisObject as? TextView ?: return@intercept chain.proceed()
                    if (view is android.widget.EditText) return@intercept chain.proceed()
                    // 首页卡片标题/UP 名也是 TextView，
                    // 长按会误触发自由复制框；首页信息流一律放行给宿主（卡片菜单自己处理）。
                    if (isHomeFeed(view)) return@intercept chain.proceed()
                    if (isSelfContext(view.context)) return@intercept chain.proceed()
                    if (CopyGuardPolicy.ALLOW_PREFIXES.any { view.javaClass.name.startsWith(it) }) {
                        return@intercept chain.proceed()
                    }
                    val text = selectedText(view)
                    if (text.isNullOrBlank() || CopyGuardPolicy.isLinkLike(text)) {
                        return@intercept chain.proceed()
                    }
                    // 记账：即使宿主自己消费长按（返回 true 不弹菜单），剪贴板钩子也能认出派生写入。
                    markLongPress()
                    val baseline = windowCount()
                    val result = chain.proceed()
                    // 宿主没弹菜单（或长按直接被消费）→ 我们兜底弹框。
                    val act = resolveActivity(view.context)
                    if (act != null) {
                        val loc = IntArray(2)
                        runCatching { view.getLocationOnScreen(loc) }
                        val x = loc[0] + view.width / 2
                        val y = loc[1] + view.height / 2
                        scheduleFallbackDialog(act, x, y, baseline)
                    }
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, SITE_TEXT_LONG_PRESS, sig, true, ok,
            reason = if (ok) "TextView long-press -> ledger + conditional fallback dialog"
            else "hook() rejected by framework")
    }

    /**
     * Activity 触摸层：**长按意图记账** + TextView 兜底弹框。
     *
     * ## 两条职责（2026-12-04 拆分，这是修「评论/动态详情页没生效」的关键）
     *
     * 1. **记账**（主职责，必成）：任何 `ACTION_DOWN` 就记一次长按意图，
     *    普通点击（按住 < 长按时长且没移动）在 `ACTION_UP` 撤回。
     *    这条不依赖能不能取到文本、不依赖混淆类名、不依赖 Compose 还是 View ——
     *    它只回答一个问题：「刚刚用户长按过吗」。剪贴板钩子（site27）拿这个答案
     *    判定「这次写入是不是长按派生的」（见 [CopyGuardPolicy.decideWithLongPress]）。
     *    9.21 的评论区（Compose + `kntr.common.comment`）和动态详情页（Opus/Compose）
     *    都靠这条生效：长按 → 宿主菜单/直接复制 → 剪贴板写入落在时间窗内 → 吞掉 + 弹框。
     *
     * 2. **兜底弹框**（尽力而为）：取得到文本就顺手弹框（宿主菜单该弹还会弹，
     *    我们的框盖在最上层）。取不到就交给第 1 条 —— 不再「取不到文本就什么都不做」。
     *
     * ## 阈值为什么改成系统值
     * 原实现硬编码 `≥550ms`、`<40px`。9.21 的 Compose 手势用的是系统
     * `ViewConfiguration.getLongPressTimeout()`（通常 400~500ms），宿主在 500ms 就
     * 认定长按并复制了，我们等 550ms 才开始 —— 时序错开，永远慢一拍。
     * 现在直接取系统值，位移阈值取 `touchSlop * 2`，与宿主同一把尺子。
     */
    internal fun installActivityLongPressHook(xp: IHookBridge) {
        val sig = SIG_TOUCH_LONG_PRESS
        val m = runCatching {
            Activity::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE_TOUCH_LONG_PRESS, sig, false, false,
                "Activity#dispatchTouchEvent(MotionEvent) not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TOUCH_LONG_PRESS, sig))
                .intercept { chain ->
                    val ev = chain.args.getOrNull(0) as? MotionEvent
                    val act0 = chain.thisObject as? Activity
                    // 记账必须在 proceed 之前完成：宿主在同一次事件里就会复制
                    // （动态详情页「长按 → 复制全部」就是按住到点即写剪贴板）。
                    if (enabled() && ev != null && act0 != null) {
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                lpDownAt = android.os.SystemClock.elapsedRealtime()
                                lpDownX = ev.rawX
                                lpDownY = ev.rawY
                                lpMoved = false
                                lpActive = true
                                lpBaselineWindows = windowCount()
                                lpSeqAtDown = clipWriteSeq.get()
                                lpLedgerAtDown = lastLongPressAt
                                lpTimeoutMs = downTimeoutMs()
                                lpSlopPx = downSlopPx(act0)
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (lpDownAt > 0 &&
                                    (Math.abs(ev.rawX - lpDownX) > lpSlopPx ||
                                        Math.abs(ev.rawY - lpDownY) > lpSlopPx)
                                ) {
                                    lpMoved = true
                                }
                            }
                        }
                    }
                    val r = chain.proceed()
                    if (!enabled() || ev == null) return@intercept r
                    val act = act0 ?: return@intercept r
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            val held = android.os.SystemClock.elapsedRealtime() - lpDownAt
                            val wasLongPress = lpDownAt > 0 && !lpMoved && held >= lpTimeoutMs
                            lpActive = false
                            lpDownAt = 0L
                            if (!wasLongPress) {
                                // 短按：这次点击如果没产生剪贴板写入，长按记账应当作废
                                // （否则「长按看菜单 → 随手点别处 → 再复制」会误弹框）。
                                scheduleLedgerExpiry(lpSeqAtDown, lpLedgerAtDown)
                                return@intercept r
                            }
                            // 确认长按：记进账本，供剪贴板钩子判定「长按派生写入」。
                            markLongPress()
                            Logger.d("roam", "copy_guard long-press ledger held=${held}ms timeout=${lpTimeoutMs}ms")
                            if (freeCopyDialog?.isShowing == true) return@intercept r
                            // 尽力弹框：宿主菜单若已弹出，就把「复制」按钮留给宿主菜单，
                            // 用户点它时由剪贴板钩子接管。
                            scheduleFallbackDialog(
                                act,
                                ev.rawX.toInt(),
                                ev.rawY.toInt(),
                                lpBaselineWindows,
                            )
                        }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, SITE_TOUCH_LONG_PRESS, sig, true, ok,
            reason = if (ok) "Activity touch: long-press ledger + conditional fallback dialog"
            else "hook() rejected by framework")
    }

    /**
     * 长按抬手后的兜底弹框（**有条件**）。
     *
     * 延迟 [FALLBACK_DIALOG_DELAY_MS] 再判断，是因为宿主菜单（BottomSheet）是长按后
     * 异步弹出的：立刻判断会永远看到「没有弹层」。
     *
     * 判断顺序：
     * 1. 我们的框已经弹了（剪贴板路径先手）→ 不重复弹；
     * 2. 宿主的弹层**新增**了（窗口数相对长按前的基线增加）→ **不弹、也不发 BACK**，
     *    把「复制」按钮留给宿主菜单，用户点它时剪贴板钩子接管；
     * 3. 没有新弹层 → 说明宿主长按没有给菜单（动态信息流/详情页直接复制的情形），
     *    取得到文本就弹自由复制框。
     *
     * @param baseline 长按**按下时**的窗口数（`windowCount()`），用于判「新增」
     */
    private fun scheduleFallbackDialog(act: Activity, x: Int, y: Int, baseline: Int) {
        Handler(Looper.getMainLooper()).postDelayed({
            if (freeCopyDialog?.isShowing == true) return@postDelayed
            if (hostPopupAppeared(baseline)) {
                Logger.d("roam", "copy_guard fallback dialog skipped: host popup appeared")
                return@postDelayed
            }
            val tv = act.window?.decorView?.let { findTextViewAt(it, x, y) }
            // 首页信息流里的文本一律放行。
            if (tv != null && isHomeFeed(tv)) {
                Logger.d("roam", "copy_guard fallback skipped: home feed")
                return@postDelayed
            }
            var text: String? = null
            var hostCtx: Context? = null
            if (tv != null && tv !is android.widget.EditText &&
                !isSelfContext(tv.context) &&
                CopyGuardPolicy.ALLOW_PREFIXES.none { tv.javaClass.name.startsWith(it) }
            ) {
                text = selectedText(tv)
                hostCtx = tv.context
            } else {
                // Compose 文本没有 TextView 节点，退回无障碍语义树按坐标取文本。
                text = findTextByAccessibility(act, x, y)
                hostCtx = act
            }
            if (text.isNullOrBlank() || CopyGuardPolicy.isLinkLike(text)) {
                Logger.d(
                    "roam",
                    "copy_guard fallback probe: tv=${tv?.javaClass?.name} " +
                        "textLen=${text?.length} link=${CopyGuardPolicy.isLinkLike(text)}",
                )
                // 纯 Compose 页面（用户空间页 LocalAuthorSpaceActivity 等）没有可取的
                // 文本节点：退回「空间页昵称/签名缓存」（来自接口响应，见 SpaceIdentity）。
                val cached = spaceFallbackText(act)
                if (cached != null) {
                    Logger.d("roam", "copy_guard touch long-press -> free-copy dialog (space cache)")
                    showFreeCopy(host = act, text = cached)
                }
                return@postDelayed
            }
            Logger.d("roam", "copy_guard touch long-press -> free-copy dialog (len=${text.length})")
            showFreeCopy(host = hostCtx, text = text)
        }, FALLBACK_DIALOG_DELAY_MS)
    }

    /** 兜底弹框的等待时长：等宿主菜单先出现，再决定谁接管。 */
    private const val FALLBACK_DIALOG_DELAY_MS = 320L

    /**
     * 纯 Compose 空间页的兜底文本。
     *
     * 9.21 空间页 `LocalAuthorSpaceActivity` 实测：View 树无 TextView、
     * `decorView` 无障碍子树为空、`AndroidComposeView` 的语义节点也取不到
     * （真机日志 `tv=null textLen=null`）。所以走接口响应缓存（[SpaceIdentity]）。
     *
     * 只在**空间页**生效：别的页面取不到文本就老老实实不弹框，不拿缓存乱填。
     */
    private fun spaceFallbackText(activity: Activity): String? {
        val cls = activity.javaClass.name
        val isSpacePage = cls.contains("authorspace") ||
            cls.contains("SpaceActivity") ||
            cls.contains("space.Space")
        Logger.d("roam", "copy_guard space probe: cls=$cls isSpace=$isSpacePage")
        if (!isSpacePage) return null
        return SpaceIdentity.text()
    }

    // site149

    /**
     * 复制类 Toast 抑制（2026-12-04，。
     *
     * ## 为什么必须单独做
     * site27 已经 `return null` 吞掉了剪贴板写入，但宿主**不看返回值**，紧接着照样
     * 弹自己的「已复制 / 复制成功」Toast。用户看到提示以为复制成功，粘贴却是旧内容 ——
     * 提示与实际行为矛盾，比没有功能更糟。
     *
     * ## 拦哪几个出口（9.21 实证）
     * `android.widget.Toast#show()` —— 平台 Toast（`Toast.getText()` 取文案）；
     * `com.bilibili.droid.toast.BToastV3#show(Context, String, int, int)` ——
     *   B站自绘 Toast 的实际出口（`ToastHelper.showToast*` 全部汇聚到这里，
     *   `classes10` 指令级：`ToastHelper#showToast(Context,String,int,int)` →
     *   `BToastV3#show`）；文案是第 2 个参数，直接可读。
     *
     * ## 只拦「伴生提示」，不拦用户主动要的
     * 双重限定：① 距上一次吞掉复制 ≤ [TOAST_SUPPRESS_WINDOW_MS]；② 文案含「复制」。
     * 因此「已复制 BV 号」「复制链接失败」「投币成功」之类不受影响。
     */

    @Volatile private var lpDownAt = 0L
    @Volatile private var lpDownX = 0f
    @Volatile private var lpDownY = 0f
    @Volatile private var lpMoved = false

    /** 手指是否还按在屏上（DOWN → UP 之间）。 */
    @Volatile private var lpActive = false

    /** 长按按下瞬间的窗口数基线（判「宿主是否新弹了菜单」）。 */
    @Volatile private var lpBaselineWindows = 0

    /** 按下瞬间的剪贴板写入序号（短按后判断「这次点击有没有真的复制」）。 */
    @Volatile private var lpSeqAtDown = 0L

    /** 按下瞬间的长按记账值（防止旧短按的延迟检查误清新长按）。 */
    @Volatile private var lpLedgerAtDown = 0L

    /** 系统长按时长（`ViewConfiguration#getLongPressTimeout`），与宿主手势同一把尺子。 */
    @Volatile private var lpTimeoutMs = 500L

    /** 位移阈值（`scaledTouchSlop * 2`），超过即视为滑动、不算长按。 */
    @Volatile private var lpSlopPx = 48f

    /**
     * 触摸参数只取一次（2026-12-14）。
     *
     * 原来每次 `ACTION_DOWN` 都 `ViewConfiguration.get(act)` —— 它每次**新建对象**
     * 并重读系统设置（真机热点：`Activity#dispatchTouchEvent` 自身 245µs/次）。
     * 这两个值在整个进程生命周期内不会变，缓存掉。
     */
    @Volatile private var vcTimeoutMs = -1L
    @Volatile private var vcSlop = -1f

    private fun downTimeoutMs(): Long {
        val c = vcTimeoutMs
        if (c > 0) return c
        val v = runCatching { android.view.ViewConfiguration.getLongPressTimeout().toLong() }
            .getOrDefault(500L)
        vcTimeoutMs = v
        return v
    }

    private fun downSlopPx(ctx: android.content.Context): Float {
        val c = vcSlop
        if (c > 0) return c
        val v = runCatching { android.view.ViewConfiguration.get(ctx).scaledTouchSlop.toFloat() }
            .getOrDefault(24f) * 2f
        vcSlop = v
        return v
    }

    /** 从坐标找最深的可见 TextView（后加入的子 View 优先）。 */
    internal fun findTextViewAt(v: View, x: Int, y: Int): TextView? {
        if (v.visibility != View.VISIBLE || !v.isShown) return null
        val r = Rect()
        if (!v.getGlobalVisibleRect(r)) return null
        if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) return null
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                findTextViewAt(v.getChildAt(i), x, y)?.let { return it }
            }
        }
        return v as? TextView
    }

    /**
     * Compose 文本的无障碍兜底：Compose 没有 TextView 节点，但会把语义文本暴露给
     * AccessibilityNodeInfo。按屏幕坐标找最深节点，取 text / contentDescription。
     *
     * ## 2026-12-04 修正：先走 Compose 自己的节点提供器
     * 只调 `decorView.createAccessibilityNodeInfo()` 在纯 Compose 页面上拿不到文本 ——
     * 真机实证（用户空间页 `LocalAuthorSpaceActivity`）返回 `tv=null textLen=null`：
     * Compose 的语义节点是 `AndroidComposeView` 通过 **AccessibilityNodeProvider**
     * 提供的**虚拟节点**，不会出现在普通 View 树的无障碍子树里。
     * 所以先找 `AndroidComposeView`，用它的 provider 从 `HOST_VIEW_ID` 开始递归。
     */
    private fun findTextByAccessibility(activity: Activity, x: Int, y: Int): String? {
        // 1) Compose 虚拟语义树（空间页/动态详情页这类纯 Compose 页面）
        val composeText = runCatching {
            val compose = findViewByClassPrefix(
                activity.window.decorView,
                "androidx.compose.ui.platform.AndroidComposeView",
            ) ?: return@runCatching null
            val provider = compose.accessibilityNodeProvider ?: return@runCatching null
            val root = provider.createAccessibilityNodeInfo(
                android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID,
            ) ?: return@runCatching null
            walkNodeForText(root, x, y)
        }.getOrNull()
        if (!composeText.isNullOrBlank()) return composeText

        // 2) 普通 View 树的无障碍子树（TextView 之外的控件）
        val root = runCatching {
            activity.window.decorView.createAccessibilityNodeInfo()
        }.getOrNull() ?: return null
        return runCatching { walkNodeForText(root, x, y) }.getOrNull()
    }

    /** 在 `AccessibilityNodeInfo` 树里按屏幕坐标找最深节点的文本。 */
    private fun walkNodeForText(root: AccessibilityNodeInfo?, x: Int, y: Int): String? {
        fun seal(node: AccessibilityNodeInfo) {
            runCatching {
                val m = node.javaClass.getDeclaredMethod("seal").apply { isAccessible = true }
                m.invoke(node)
            }
        }
        fun walk(node: AccessibilityNodeInfo?): String? {
            if (node == null) return null
            seal(node)
            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }.getOrElse { return null }
            if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) return null
            for (i in 0 until runCatching { node.childCount }.getOrDefault(0)) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                walk(child)?.let { return it }
            }
            return node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        }
        return runCatching { walk(root) }.getOrNull()
    }

    /** 按类名前缀在 View 树里找第一个匹配的 View（Compose 宿主等）。 */
    private fun findViewByClassPrefix(v: View, prefix: String): View? {
        if (v.javaClass.name.startsWith(prefix)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findViewByClassPrefix(v.getChildAt(i), prefix)?.let { return it }
            }
        }
        return null
    }

    // 取值

    /**
     * 调用栈类名（由内向外）。取不到就返回空表 → 分类为 UNKNOWN → 放行。
     *
     * F1 修正：去掉前导本模块帧（`dropWhile`）—— 拦截器 lambda 恒在栈顶，若不去掉，
     * 栈里必然出现本模块包名，旧逻辑据此返回 SELF → 恒放行 → 整个治理功能在真机上失效。
     * 自噬判定改用非栈信号（[SELF_CLIP_LABEL]），见 [isSelfClip]。
     */
    internal fun frames(): List<String> =
        runCatching {
            Throwable().stackTrace.map { it.className }
                .dropWhile { it.startsWith(CopyGuardPolicy.SELF_PACKAGE) }
        }.getOrDefault(emptyList())

    /**
     * 诊断用：把栈帧压成一行（只保留 `a.b.C` 形态的类名，丢掉 `$lambda$`/`$1` 噪音前缀重复）。
     *
     * 用途是「把 9.21 的真实来源类补进 [CopyGuardPolicy.LONG_PRESS_PREFIXES]」，
     * 所以只取最近的 [DIAG_STACK_DEPTH] 帧，且去掉连续重复（Kotlin lambda 会连出多帧同名类）。
     */
    private fun topFrames(stack: List<String>): String {
        val out = ArrayList<String>(DIAG_STACK_DEPTH)
        for (f in stack) {
            if (out.size >= DIAG_STACK_DEPTH) break
            val cls = f.substringBefore('$')
            if (out.isNotEmpty() && out.last() == cls) continue
            out.add(cls)
        }
        return out.joinToString("<")
    }

    /** 剪贴板正文：`Item#text` 优先（不需要 Context），退回 `uri`（不 coerce，避免额外 IO）。 */
    internal fun clipboardText(clip: ClipData?): String? {
        if (clip == null) return null
        return runCatching { clip.getItemAt(0)?.text?.toString() }.getOrNull()
            ?: runCatching { clip.getItemAt(0)?.uri?.toString() }.getOrNull()
    }

    /** 选中文本优先，无选区则整段文本（对齐 `AbstractC0550z1.E(textView, CharSequence.class)` 的取文语义）。 */
    internal fun selectedText(view: TextView): String? = runCatching {
        val start = view.selectionStart
        val end = view.selectionEnd
        val full = view.text
        if (start in 0 until end && end <= full.length) full.subSequence(start, end).toString()
        else full?.toString()
    }.getOrNull()

    /** 自噬信号（F1 修正）：ClipData label 为本模块自由复制标记 → 直接放行（非栈信号）。 */
    private fun isSelfClip(clip: ClipData?): Boolean = runCatching {
        clip?.description?.label?.toString() == SELF_CLIP_LABEL
    }.getOrDefault(false)

    /** 本模块自己的 Context（自由复制框等）→ 直接放行（F4 修正）。 */
    internal fun isSelfContext(ctx: Context?): Boolean = runCatching {
        ctx?.javaClass?.name?.startsWith(CopyGuardPolicy.SELF_PACKAGE) == true
    }.getOrDefault(false)

    // 自由复制框

    /**
     * 取当前**真正在前台**的 Activity。
     *
     * ## 为什么不能只用 `Activity#onResume` 跟踪（2026-12-04 真机实证）
     * 9.21 的页面栈里 `MainActivityV2` 长期驻留，视频详情页（`UnitedBizDetailsActivity`）、
     * 动态详情页都是**独立 Activity**，而它们的 `onResume` 未必经过我们钩住的
     * `android.app.Activity#onResume`（子类 override 后不调 super 就漏）。
     * 真机日志直接暴露了后果：在视频评论区长按，自由复制框被挂到后台的
     * `MainActivityV2` 上 —— 用户看不到框，只看到宿主自己弹的「复制成功」提示，
     * 主观感受就是「自由复制没生效」。
     *
     * 所以优先反射 `ActivityThread#mActivities`（`ArrayMap<IBinder, ActivityClientRecord>`），
     * 取 `!paused && !stopped` 的那一个。这条路径不依赖任何宿主动作，也不依赖混淆类名。
     */
    private fun currentTopActivity(): Activity? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = atClass.getMethod("currentActivityThread").invoke(null)
        val f = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = f.get(at) as? Map<*, *> ?: return null
        var best: Activity? = null
        for (rec in map.values) {
            if (rec == null) continue
            val rc = rec.javaClass
            val act = runCatching {
                rc.getDeclaredField("activity").apply { isAccessible = true }.get(rec)
            }.getOrNull() as? Activity ?: continue
            if (act.isFinishing || act.isDestroyed) continue
            val paused = runCatching {
                rc.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(rec)
            }.getOrDefault(false)
            val stopped = runCatching {
                rc.getDeclaredField("stopped").apply { isAccessible = true }.getBoolean(rec)
            }.getOrDefault(false)
            if (!paused && !stopped) best = act
        }
        best
    }.getOrNull()

    private fun resolveActivity(host: Context?): Activity? {
        // 1) 真前台（最可靠）：`ActivityThread#mActivities` 里没 paused/stopped 的那个。
        currentTopActivity()?.let { return it }
        // 2) 退一步：`Activity#onResume` 跟踪到的最近一个（可能滞后，仅兜底）。
        val tracked = recentActivity?.get()
        if (tracked != null && !tracked.isFinishing && !tracked.isDestroyed) return tracked
        // 3) 最后才用 host 的 Context 链（可能指向后台 Activity）。
        var ctx: Context? = host
        var guard = 0
        while (ctx != null && ctx !is Activity && guard < 8) {
            ctx = (ctx as? android.content.ContextWrapper)?.baseContext
            guard++
        }
        val fromHost = ctx as? Activity
        return fromHost?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    /**
     * 当前进程的窗口数（`WindowManagerGlobal.mViews.size`）。
     *
     * 用来判断「宿主刚弹了菜单没有」：长按**之前**记一个基线，延迟后再取一次，
     * 数量增加 ⇒ 宿主新加了弹层（BottomSheet/Dialog）。用增量而不是绝对值，
     * 是因为 B站 常驻有弹幕层/悬浮窗等额外窗口，绝对值判断必然误报。
     */
    // 200ms TTL：`windowCount()` 每次 `ACTION_DOWN` 都调（反射 WindowManagerGlobal.mViews），
    // 真机计量 `Activity#dispatchTouchEvent` 145µs/次。窗口数在 200ms 内的变化
    // （长按弹层）不需要精确到毫秒级，缓存可接受。
    @Volatile private var windowCountAt = 0L
    @Volatile private var windowCountCached = 0

    private fun windowCount(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - windowCountAt < 200L) return windowCountCached
        val v = runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val wmg = wmgClass.getMethod("getInstance").invoke(null)
            val viewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
            (viewsField.get(wmg) as? List<*>)?.size ?: 0
        }.getOrDefault(0)
        windowCountCached = v
        windowCountAt = now
        return v
    }

    /** 宿主是否在 [baseline] 之后新加了弹层。 */
    private fun hostPopupAppeared(baseline: Int): Boolean {
        val now = windowCount()
        return baseline > 0 && now > baseline
    }

    /**
     * 自由复制框（对齐 `K5.d()`）：标题「自由复制内容」+ 可自由选择的正文 +
     * 「复制全部」（**写剪贴板时 label = [SELF_CLIP_LABEL] → 钩子读 label 直接放行**，
     * 不会自己吞掉自己；F1 修正后自噬信号改为非栈判定）。
     *
     * 2026-12-27：改用模块风格弹窗 [NoticeDialog]（跟随模块的界面风格 Material / MIUIX、
     * 深浅、主题色、字体大小；正文 `selectable=true` 仍可长按自由选择），不再用宿主主题的
     * AlertDialog。极少数弹不出模块弹窗的情况回退原 AlertDialog，避免长按复制没反应。
     */
    internal fun showFreeCopy(host: Context?, text: String) {
        if (text.isEmpty()) return
        val activity = resolveActivity(host)
        if (activity == null) {
            Logger.d("roam", "copy_guard dialog skipped: no host activity")
            return
        }
        val existing = freeCopyDialog
        if (existing != null && existing.isShowing) {
            Logger.d("roam", "copy_guard dialog skipped: already open")
            return
        }
        Handler(Looper.getMainLooper()).post {
            runCatching {
                // 模块风格弹窗（Material 描边小按钮 / MIUIX 胶囊主按钮），与模块菜单一致。
                val dialog = NoticeDialog.show(
                    activity,
                    title = CopyGuardPolicy.DIALOG_TITLE,
                    body = text,
                    positive = CopyGuardPolicy.BUTTON_COPY_ALL,
                    onPositive = { writeClipboard(activity, text) },
                    negative = CopyGuardPolicy.BUTTON_CLOSE,
                    selectable = true,
                )
                if (dialog != null) {
                    dialog.setOnDismissListener { freeCopyDialog = null }
                    freeCopyDialog = dialog
                    Logger.i(
                        "roam",
                        "copy_guard dialog shown module showing=${dialog.isShowing} host=${activity.javaClass.name}",
                    )
                    return@runCatching
                }
                // 兜底：保留原宿主 AlertDialog 样式（dialogThemeOf），行为与旧版一致。
                val fallback = AlertDialog.Builder(activity, dialogThemeOf(activity))
                    .setTitle(CopyGuardPolicy.DIALOG_TITLE)
                    .setMessage(text)
                    .setPositiveButton(CopyGuardPolicy.BUTTON_COPY_ALL) { _, _ -> writeClipboard(activity, text) }
                    .setNegativeButton(CopyGuardPolicy.BUTTON_CLOSE, null)
                    .setOnDismissListener { freeCopyDialog = null }
                    .create()
                fallback.setOnShowListener {
                    runCatching {
                        fallback.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
                    }
                }
                freeCopyDialog = fallback
                fallback.show()
                Logger.i(
                    "roam",
                    "copy_guard dialog shown fallback showing=${fallback.isShowing} host=${activity.javaClass.name}",
                )
            }.onFailure {
                freeCopyDialog = null
                Logger.w("roam", "copy_guard dialog failed: ${it.javaClass.simpleName}")
            }
        }
    }

    private fun writeClipboard(ctx: Context, text: String) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(SELF_CLIP_LABEL, text))
        }
    }

}
