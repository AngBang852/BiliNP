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
 * 复制治理（2026-12-03 合并为单开关「长按自由复制」）。
 *
 * ## 语义
 * 开关开：长按文本复制时**吞掉原剪贴板写入**，并弹「自由复制内容」对话框
 * （`setTextIsSelectable(true)`，用户想复制哪段就选哪段）。
 * 开关关：零动作，宿主行为原样。
 *
 * ## 实现语义
 * `comment_copy`（去除长按复制）＝ 静默吞掉，减少误触；
 * `comment_copy_enhance`（长按自由复制）＝ 吞掉后弹自由复制框；
 * `copy_comment`（评论自由复制）＝ 复制后弹框。
 * 用户把前两项合并成「长按自由复制」：只保留「吞掉 + 弹框」，不再提供静默拦截形态。
 *
 * ## 7.4.0 现实与等价重建（本文件的核心决策）
 * | 锚 | 7.4.0 状况 | 本模块锚 |
 * |---|---|---|
 * | `CommentMoreMenuItemHolder#y3` | **不存在**：18 个 dex 全量字节扫描 `CommentMoreMenuItemHolder`/`comment3` 均 0 命中 | 改钩剪贴板汇聚点 |
 * | 7 组槽位类 + `onLongClick` | 槽位表是自己的版本映射，7.4.0 类名/方法名对不上 | 改钩剪贴板汇聚点 |
 * | `dy_card_text` 等 5 个资源 id | 7.4.0 dex 无此串（资源名在 `resources.arsc`，且这些 id 名未命中） | 不需要：正文从 `ClipData` 直接取 |
 *
 * 于是本模块用**两个框架级公开 API** 覆盖同一条语义链：
 *
 * 1. **site27**：`android.content.ClipboardManager#setPrimaryClip(ClipData)`
 *    —— 所有复制的唯一汇聚点（7.4.0 指令级实测 18 处写入点全走这里）；
 * 2. **site28**：`android.widget.TextView#onTextContextMenuItem(int)`
 *    —— 平台文本选择菜单的「复制」项，即**精确的长按→选择→复制**路径；
 * 3. **site29**：`android.app.Activity#onResume()` —— 只为一个目的：site27 触发时
 *    栈上没有 View，拿不到 Context 弹框，需要一个"当前 Activity"宿主。
 *
 * ## 诚实的边界（不粉饰）
 * site28 只钩 `TextView` 自己声明的实现：**子类 override 拦不到**。7.4.0 的评论/动态
 *   长按多走 App 自己的菜单（不经过平台选择菜单），所以真正生效的是 site27；
 *   site28 是"平台选择路径"的精确补网，命中即最准（能拿到选中区间）。
 * site27 依赖调用栈分类（[CopyGuardPolicy.classify]），分类表来自 7.4.0 指令级剪贴板
 *   写入点实测；**表中没有的来源一律放行**（宁可少管，不可误伤）。
 * 无 Activity 可弹框时**只拦截不弹框**（并记日志），不伪造一个看不见的 UI。
 *
 * 开关语义、判定表与"链接类文本永不拦截"的纪律见 [CopyGuardPolicy]。
 */
internal object CopyGuardFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号：site26 已被 JsonHookFeature（AccountMine.mine_dims）占用。 */
    internal const val SITE_CLIPBOARD = 27
    internal const val SITE_TEXT_MENU = 28
    internal const val SITE_ACTIVITY = 29

    /**
     * site143/144（2026-11-07 t3）：**长按入口层**——此前只有剪贴板汇聚点（复制发生后治理），
     * 菜单仍会弹； `comment_copy` 的真实语义是「长按直接吞掉 / 弹自由复制框」，
     * 需要 hook 在**动作方法/长按监听**上。dex 证据（dataset-1 = 7.4.0 base.apk）：
     * 简介：`tv.danmaku.bili.ui.video.section.info.m#Q2(Z,String)V`（method_idx 13843，
     *   类内唯一）=  `DescCopyFingerprint` 同形（"clipboard"+"text" → ClipData.newPlainText
     *   → setPrimaryClip + toast），Z=isBv、String=desc 正文；
     * 评论：`com.bilibili.app.comm.comment2.phoenix.view.i#onLongClick(View)Z`（method_idx
     *   6543，CommentCopyNewFingerprint 的 identity 类型 `CommentMessageWidget` 在 7.4.0 在位；
     *   链路 onLongClick → Widget.a3 → d3 → command）。
     */
    internal const val SITE_DESC_COPY = 143
    internal const val SITE_COMMENT_LONG = 144

    /** 9.21 评论长按入口（`CommentMessageWidget` 构造时设置的 listener）。 */
    internal const val SITE_COMMENT_LONG_921 = 145

    /** 通用 TextView 长按入口（评论/简介/标题/动态正文都走 TextView.performLongClick）。 */
    internal const val SITE_TEXT_LONG_PRESS = 146

    /** Activity 触摸层长按兜底（宿主自己消费长按、没有 OnLongClickListener 的 TextView）。 */
    internal const val SITE_TOUCH_LONG_PRESS = 147

    /** 9.21 评论3（comment3）holder 的三个长按 listener（tuu/vuu/muu）。 */
    internal const val SITE_COMMENT3_LONG_PRESS = 148

    /**
     * 复制成功的 Toast 抑制（2026-12-04）。
     *
     * 开启自由复制时屏蔽原有的长按复制：剪贴板写入已经被 site27 吞掉，
     * 但宿主**不看返回值**，照样弹自己的「已复制 / 复制成功」Toast —— 用户看到的
     * 就是「复制提示还在，但粘贴出来是旧内容」，自相矛盾。
     *
     * 所以这里在 Toast 的**最底层出口**拦一次：只拦「刚吞过一次复制」之后
     * [TOAST_SUPPRESS_WINDOW_MS] 内、且文案含「复制」的 Toast。时间窗 + 关键词
     * 双重限定，避免把「已复制 BV 号」「复制链接失败」这类**用户主动要的**提示误伤。
     */
    internal const val SITE_TOAST = 149

    internal const val SIG_TOAST = "roam.copy_guard(Toast.show suppressed after swallowed copy)"

    internal const val SIG_DESC_COPY = "roam.copy_guard(video.section.info.m#Q2 desc-copy)"
    internal const val SIG_COMMENT_LONG = "roam.copy_guard(comment2 phoenix view.i#onLongClick)"
    internal const val SIG_COMMENT_LONG_921 = "roam.copy_guard(9.21 CommentMessageWidget long-click listener)"
    internal const val SIG_TEXT_LONG_PRESS = "roam.copy_guard(View.performLongClick on TextView)"
    internal const val SIG_TOUCH_LONG_PRESS = "roam.copy_guard(Activity.dispatchTouchEvent long-press)"
    internal const val SIG_COMMENT3_LONG_PRESS = "roam.copy_guard(comment3 holder tuu/vuu/muu#onLongClick)"

    /** 视频简介 section 的复制动作宿主类（7.4.0 混淆名 `m`，升级后 MISS 如实登记）。 */
    private const val CLS_DESC_SECTION = "tv.danmaku.bili.ui.video.section.info.m"

    /** 简介复制动作方法名（dex 13843，类内唯一 (Z,String)V）。 */
    private const val M_DESC_COPY = "Q2"

    /** 评论2 长按监听类（`onLongClick` 是接口方法名，跨版本稳定；类名 7.4.0 混淆 `i`）。 */
    private const val CLS_COMMENT_LONG = "com.bilibili.app.comm.comment2.phoenix.view.i"

    /** 9.21 评论长按 listener（dex 实测 `Lxiv; implements View.OnLongClickListener`）。 */
    private const val CLS_COMMENT_LONG_921 = "xiv"

    internal const val SIG_CLIPBOARD = "roam.copy_guard(ClipboardManager.setPrimaryClip)"
    internal const val SIG_TEXT_MENU = "roam.copy_guard(TextView.onTextContextMenuItem)"
    internal const val SIG_ACTIVITY = "roam.copy_guard(Activity.onResume host)"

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
    internal const val ANDROID_ID_COPY = 16908321

    /** 自由复制框「复制全部」写入剪贴板的 label —— 作为自噬信号（非栈判定，F1 修正）。 */
    internal const val SELF_CLIP_LABEL = "bilipnp-free-copy"

    /** 只用于"当前 Activity"的弱引用；不做任何强持有。 */
    @Volatile
    private var recentActivity: WeakReference<Activity>? = null

    /** 当前自由复制框；用 `isShowing` 判断，避免系统强制 dismiss 后布尔标记卡死。 */
    @Volatile private var freeCopyDialog: Dialog? = null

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
    private fun markLongPress() {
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
    private fun longPressAgeMs(): Long {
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
    private fun consumeLongPress() {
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
    @Volatile private var lastSwallowAt = 0L

    /** 吞掉复制后多久内的「复制」类 Toast 视为伴生提示。 */
    private const val TOAST_SUPPRESS_WINDOW_MS = 2_500L

    // 开关读取

    /** 单开关：长按自由复制（默认关，BLOCKER-3：装上即无行为变化）。 */
    private fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_COMMENT_COPY_ENHANCE)

    /**
     * 供 [SpaceJsonFeature] 判定是否要为了「空间页昵称/签名缓存」而装 okhttp 钩子。
     *
     * 空间页是纯 Compose，长按取不到文本（真机实证），只能从接口响应里拿
     * 昵称/签名（见 [SpaceIdentity]）。开关关着就不必多挂一条钩子。
     */
    internal fun enabledForSpace(): Boolean = enabled()

    // 安装

    fun install(xp: IHookBridge, cl: ClassLoader) {
        // 框架锚点不需要宿主 ClassLoader（三个目标类都在 bootclasspath 上，
        // 用 `Xxx::class.java` 直接解析 —— 这也正是本方案"抗混淆"的根据）。
        if (!RoamFeature.enabled()) {
            registerAll(resolved = true, armed = false, reason = "roam master/feature off (gate)")
            return
        }

        // 不在装钩阶段按开关短路：钩子内部每次调用现查 enabled()，
        // 用户菜单里打开/关闭都免重启（入口先行 9.21 默认关，尤其需要这一点）。
        installActivityTracking(xp)
        installClipboardHook(xp)
        installTextMenuHook(xp)
        // t3（2026-11-07）：长按入口层——把「长按自由复制」接到真实动作上
        installDescCopyHook(xp, cl)
        installCommentLongClickHook(xp, cl)
        installCommentLongClick921(xp, cl)
        installComment3LongPress(xp, cl)
        installTextLongPressHook(xp)
        installActivityLongPressHook(xp)
        installToastSuppressHook(xp, cl)
        Logger.i("roam", "copy_guard state free_copy=${enabled()}")
        Logger.i("roam", HookRegistry.report())
    }

    private fun registerAll(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE_CLIPBOARD, SIG_CLIPBOARD, resolved, armed, reason)
        HookRegistry.register(F, SITE_TEXT_MENU, SIG_TEXT_MENU, resolved, armed, reason)
        HookRegistry.register(F, SITE_ACTIVITY, SIG_ACTIVITY, resolved, armed, reason)
    }

    // site29

    /**
     * 当前 Activity 跟踪。**只为弹框宿主存在**，不参与任何判定。
     * 钩 `android.app.Activity#onResume`：宿主绝大多数 Activity 都会 `super.onResume()`，
     * 因此这条路径足以拿到"前台页面"；拿不到就退化为"只拦截、不弹框"。
     */
    private fun installActivityTracking(xp: IHookBridge) {
        val onResume = runCatching { Activity::class.java.getDeclaredMethod("onResume") }.getOrNull()
        if (onResume == null) {
            HookRegistry.register(
                F, SITE_ACTIVITY, SIG_ACTIVITY, resolved = false, armed = false,
                reason = "Activity#onResume(int) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(onResume)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_ACTIVITY, SIG_ACTIVITY))
                .intercept { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? Activity)?.let { recentActivity = WeakReference(it) }
                    result
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard activity hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_ACTIVITY, SIG_ACTIVITY, resolved = true, armed = armed,
            reason = if (armed) "dialog host tracking (Activity#onResume)" else "hook() rejected by framework",
        )
    }

    // site27

    private fun installClipboardHook(xp: IHookBridge) {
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

    private fun installTextMenuHook(xp: IHookBridge) {
        val method = runCatching {
            TextView::class.java.getDeclaredMethod("onTextContextMenuItem", Int::class.javaPrimitiveType)
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(
                F, SITE_TEXT_MENU, SIG_TEXT_MENU, resolved = false, armed = false,
                reason = "TextView#onTextContextMenuItem(int) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TEXT_MENU, SIG_TEXT_MENU))
                .intercept { chain ->
                    val id = chain.args.getOrNull(0) as? Int
                    val view = chain.thisObject as? TextView
                    if (id != ANDROID_ID_COPY || view == null) {
                        return@intercept chain.proceed()
                    }
                    // F4 修正：本模块自己的 TextView（自由复制框正文等）直接放行。
                    // view.context 属于本模块包名时放行；自由复制框正打开时也放行（框内正文长按选择）。
                    if (isSelfContext(view.context) || freeCopyDialog?.isShowing == true) {
                        return@intercept chain.proceed()
                    }
                    val text = selectedText(view)
                    val origin = CopyGuardPolicy.classify(frames())
                    val decision = CopyGuardPolicy.decideWithLongPress(
                        enabled = enabled(),
                        origin = origin,
                        text = text,
                        longPressAgeMs = longPressAgeMs(),
                    )
                    when {
                        decision.swallow -> {
                            Logger.d("roam", "copy_guard textmenu ${CopyGuardPolicy.describe(origin, decision)}")
                            consumeLongPress()
                            if (decision.showDialog) showFreeCopy(host = view.context, text = text.orEmpty())
                            true // 已消费：平台不再执行复制
                        }
                        else -> {
                            val result = chain.proceed()
                            if (decision.showDialog) {
                                Logger.d("roam", "copy_guard textmenu ${CopyGuardPolicy.describe(origin, decision)}")
                                showFreeCopy(host = view.context, text = text.orEmpty())
                            }
                            result
                        }
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard textmenu hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_TEXT_MENU, SIG_TEXT_MENU, resolved = true, armed = armed,
            reason = if (armed) "platform text-selection copy guarded (precise long-press path)"
            else "hook() rejected by framework",
        )
    }

    // site143/144（t3）

    /**
     * 视频简介复制动作（dex 13843）：宿主简介区「复制」菜单项的处理器，
     * 方法体 = `ClipData.newPlainText("text", desc)` → `setPrimaryClip` + toast。
     *  `DescCopyFingerprint` 的运行期等价（方法头插桩 → before 判定）：
     * 开关开 → **不 proceed**（复制不发生、toast 也不弹）+ 弹「自由复制内容」框
     * （正文 = 参数 desc）；开关关 → 原样放行。
     */
    private fun installDescCopyHook(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(CLS_DESC_SECTION, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE_DESC_COPY, SIG_DESC_COPY, false, false,
                "$CLS_DESC_SECTION not found on host（宿主改版？）")
            return
        }
        val method = cls.declaredMethods.firstOrNull { m ->
            m.name == M_DESC_COPY &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == java.lang.Boolean.TYPE &&
                m.parameterTypes[1] == String::class.java &&
                m.returnType == Void.TYPE
        }
        if (method == null) {
            HookRegistry.register(F, SITE_DESC_COPY, SIG_DESC_COPY, false, false,
                "$CLS_DESC_SECTION#$M_DESC_COPY(Z,String)V 形状取不到（7.4.0 混淆名，升级后如实 MISS）")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_DESC_COPY, SIG_DESC_COPY))
                .intercept { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val desc = chain.args.getOrNull(1) as? String
                    Logger.d("roam", "copy_guard desc-copy -> free-copy dialog")
                    showFreeCopy(host = null, text = desc.orEmpty())
                    null
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard desc hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_DESC_COPY, SIG_DESC_COPY, true, armed,
            reason = if (armed) "video desc copy action guarded before-run (swallow / free-copy dialog)"
            else "hook() rejected by framework",
        )
    }

    /**
     * 评论2 长按监听（dex 6543，`onLongClick` 名字跨版本稳定）：
     * 宿主长按评论 = 这里的返回值；返回 true 即消费事件。
     *
     * ## 2026-12-04 行为修正
     * 原实现「返回 true 吞掉长按 + 立刻弹框」，导致官方菜单永远不出现。
     * 交互为「长按 → 官方菜单 → 点复制 → 弹自由复制框」，所以改成只记账 + 放行。
     */
    private fun installCommentLongClickHook(xp: IHookBridge, cl: ClassLoader) {
        // 9.24：comment2 phoenix 的 listener 是 `j5w`（holds `CommentMessageWidget`），旧 `i` 已不存在。
        // 9.25：同一 listener 改名为 `ruw`（字段 b=CommentMessageWidget，构造器 (ql62, CommentMessageWidget)）。
        val cls = listOf("ruw", "j5w", CLS_COMMENT_LONG).firstNotNullOfOrNull { name ->
            runCatching { Class.forName(name, false, cl) }.getOrNull()
                ?.takeIf { View.OnLongClickListener::class.java.isAssignableFrom(it) }
        }
        if (cls == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG, SIG_COMMENT_LONG, false, false,
                "$CLS_COMMENT_LONG / j5w not found on host（宿主改版？）")
            return
        }
        val method = runCatching { cls.getDeclaredMethod("onLongClick", View::class.java) }.getOrNull()
        if (method == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG, SIG_COMMENT_LONG, false, false,
                "$CLS_COMMENT_LONG#onLongClick(View)Z 取不到")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_COMMENT_LONG, SIG_COMMENT_LONG))
                .intercept { chain ->
                    // 只记账：官方长按菜单照常弹出（菜单里的复制 → 弹自由复制框）。
                    if (enabled()) markLongPress()
                    chain.proceed()
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard comment hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_COMMENT_LONG, SIG_COMMENT_LONG, true, armed,
            reason = if (armed) "comment2 long-click -> long-press ledger (host menu kept)"
            else "hook() rejected by framework",
        )
    }

    /**
     * 9.21 评论长按入口：`CommentMessageWidget` 构造时 `setOnLongClickListener(new xiv())`。
     *
     * 9.21 已没有 7.4.0 的 `comment2.phoenix.view.i`；当前 9.21.0 的 listener 是 `Lxiv;`
     * （dex 实测：`xiv implements View.OnLongClickListener`，`onLongClick(View)Z`）。
     * 与 7.4.0 的 `i` 一样，混淆名只对当前版本成立；MISS 时如实登记，不静默。
     *
     * ## 交互
     * 原实现「返回 true 吞掉长按 + 立刻弹自由复制框」。目标行为是：
     * **长按评论 → B站官方菜单（含「复制」）→ 点「复制」→ 弹自由复制框**。
     * 所以这里改成「只记账、不吞事件」：`markLongPress()` 之后 `proceed()`，
     * 官方菜单照常弹出；用户点菜单里的「复制」时，剪贴板钩子（site27）凭账本
     * 认出「这是长按派生的复制」，吞掉原写入并弹框。
     */
    private fun installCommentLongClick921(xp: IHookBridge, cl: ClassLoader) {
        val sig = SIG_COMMENT_LONG_921
        // 9.24：comment2 phoenix 的 listener 改名成 `j5w`（字段 `CommentMessageWidget`），
        //   旧的 xiv 回退。9.25：j5w → ruw（字段 b=CommentMessageWidget）。
        val cls = listOf("ruw", "j5w", CLS_COMMENT_LONG_921).firstNotNullOfOrNull { name ->
            runCatching { Class.forName(name, false, cl) }.getOrNull()
                ?.takeIf { View.OnLongClickListener::class.java.isAssignableFrom(it) }
        }
        if (cls == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG_921, sig, false, false,
                "$CLS_COMMENT_LONG_921 / j5w not found on host")
            return
        }
        val m = cls.declaredMethods.firstOrNull {
            it.name == "onLongClick" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == View::class.java &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        if (m == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG_921, sig, false, false,
                "$CLS_COMMENT_LONG_921#onLongClick(View)Z not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_COMMENT_LONG_921, sig))
                .intercept { chain ->
                    // 只记账：让官方长按菜单照常弹出。
                    if (enabled()) {
                        markLongPress()
                        Logger.d("roam", "copy_guard comment long-click 9.21 -> ledger marked (host menu kept)")
                    }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, SITE_COMMENT_LONG_921, sig, true, ok,
            reason = if (ok) "$CLS_COMMENT_LONG_921#onLongClick -> long-press ledger (host menu kept)"
            else "hook() rejected by framework")
    }

    /**
     * 9.21 评论3（comment3）长按入口。
     *
     * dex 实测：`com.bilibili.app.comment3.ui.holder.d` 在构造器里给三个 View 设了
     * `View.OnLongClickListener`，实现类分别是 `Ltuu;` / `Lvuu;` / `Lmuu;`
     * （`hxsVar.c` / `hxsVar.i` / `s0()`）。评论正文是 `hxsVar.i` → `vuu`。
     * 这里三个都挂；取不到文本就放行，不会误吞头像/整卡的长按。
     */
    private fun installComment3LongPress(xp: IHookBridge, cl: ClassLoader) {
        val sig = SIG_COMMENT3_LONG_PRESS
        var armed = 0
        // 9.24：三个 listener 被 R8 改名为 igv / qgv / wgv（另有 etv 也实现 OnLongClick），
        //   共同特征：字段里同时有 `CommentContentRichTextHandler` + `CommentItem`。
        // 9.25：三个 listener 改名为 e6w / k6w / q6w（同样的 5 字段结构；etv 已不在），
        //   逐个试，命中就挂；旧名留作回退。
        for (clsName in listOf("e6w", "k6w", "q6w", "igv", "qgv", "wgv", "etv", "tuu", "vuu", "muu")) {
            val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
            if (!View.OnLongClickListener::class.java.isAssignableFrom(cls)) continue
            val m = cls.declaredMethods.firstOrNull {
                it.name == "onLongClick" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == View::class.java &&
                    it.returnType == Boolean::class.javaPrimitiveType
            } ?: continue
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_COMMENT3_LONG_PRESS, "$sig#$clsName"))
                    .intercept { chain ->
                        // 只记账：官方长按菜单照常弹出（菜单里的复制 → 弹自由复制框）。
                        if (enabled()) markLongPress()
                        chain.proceed()
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }
        HookRegistry.register(F, SITE_COMMENT3_LONG_PRESS, sig, true, armed > 0,
            reason = if (armed > 0) "comment3 holder listeners -> long-press ledger ($armed/3)"
            else "comment3 tuu/vuu/muu not found")
    }

    /**
     * 通用 TextView 长按入口（2026-12-03 评论/简介/标题/动态都没用）。
     *
     * 9.21 的简介、标题、动态正文最终都落在 `TextView` 上；hook 框架
     * `View#performLongClick()Z`，不依赖各页面的混淆类名。
     *
     * ## 要的交互，与 site145/148 一致）
     * 原实现「返回 true 吞掉长按 + 立刻弹框」，结果宿主菜单永远不出现 ——
     * 交互为「长按 → 官方菜单 → 点复制 → 弹自由复制框」。改成：
     * 1. `markLongPress()` 记账（供剪贴板钩子认出长按派生的复制）；
     * 2. `proceed()` 让宿主照常弹菜单；
     * 3. 宿主**没有**弹菜单时（动态信息流/详情页那种长按即复制的情形），
     *    延迟一拍再弹自由复制框兜底（[scheduleFallbackDialog] 同一套判定）。
     *
     * 边界：EditText（输入框）不拦；播放器进度/聊天等 `ALLOW_PREFIXES` 不拦；
     * 本模块自己的对话框（模块 Context）不拦；链接类文本不拦。
     */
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

    private fun installTextLongPressHook(xp: IHookBridge) {        val sig = SIG_TEXT_LONG_PRESS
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
    private fun installActivityLongPressHook(xp: IHookBridge) {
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
    private fun installToastSuppressHook(xp: IHookBridge, cl: ClassLoader) {
        var armed = 0

        // 1) 平台 Toast ----
        val platform = runCatching {
            android.widget.Toast::class.java.getDeclaredMethod("show")
        }.getOrNull()
        if (platform != null) {
            val ok = runCatching {
                xp.hook(platform)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_TOAST, "$SIG_TOAST#Toast"))
                    .intercept { chain ->
                        val toast = chain.thisObject as? android.widget.Toast
                        val text = toastText(toast)
                        if (shouldSuppressCopyToast(text)) {
                            Logger.d("roam", "copy_guard toast suppressed (platform)")
                            return@intercept null
                        }
                        chain.proceed()
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }

        // 2) B站自绘 Toast（ToastHelper 的唯一出口）----
        // 必须用**宿主 ClassLoader** 解析：`CopyGuardFeature::class.java.classLoader`
        // 是模块自己的 Loader，看不到宿主的 `com.bilibili.droid.toast.BToastV3`
        // （2026-12-04 真机首测只 ARM 了 1 个入口，就是踩了这个坑）。
        val bToast = runCatching { Class.forName("com.bilibili.droid.toast.BToastV3", false, cl) }
            .getOrNull()
        if (bToast != null) {
            for (m in bToast.declaredMethods) {
                val isTextShow = m.name == "show" &&
                    m.parameterCount == 4 &&
                    m.parameterTypes[0] == Context::class.java &&
                    m.parameterTypes[1] == String::class.java
                val isToastShow = m.name == "show" &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == android.widget.Toast::class.java
                if (!isTextShow && !isToastShow) continue
                val ok = runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE_TOAST, "$SIG_TOAST#BToastV3${m.parameterCount}"))
                        .intercept { chain ->
                            val text = when {
                                isTextShow -> chain.args.getOrNull(1) as? String
                                else -> runCatching {
                                    toastText(chain.args.getOrNull(0) as? android.widget.Toast)
                                }.getOrNull()
                            }
                            if (shouldSuppressCopyToast(text)) {
                                Logger.d("roam", "copy_guard toast suppressed (BToastV3)")
                                return@intercept null
                            }
                            chain.proceed()
                        }
                    true
                }.getOrElse { false }
                if (ok) armed++
            }
        }

        HookRegistry.register(F, SITE_TOAST, SIG_TOAST, true, armed > 0,
            reason = if (armed > 0) "copy toast suppressed after swallowed copy ($armed entry)"
            else "toast entry not found")
    }

    /** 是否属于「刚吞掉复制」的伴生 Toast（见 [installToastSuppressHook] 的双重限定）。 */
    private fun shouldSuppressCopyToast(text: String?): Boolean {
        if (!enabled()) return false
        if (text.isNullOrBlank() || !text.contains("复制")) return false
        val at = lastSwallowAt
        if (at <= 0L) return false
        val age = android.os.SystemClock.elapsedRealtime() - at
        return age in 0..TOAST_SUPPRESS_WINDOW_MS
    }

    /**
     * 取 Toast 的文案。
     *
     * `Toast#getText()` 是**隐藏 API**（`@UnsupportedAppUsage`，Kotlin 直接调不到），
     * 所以反射读 `mText` 字段；自定义 View 的 Toast 没有 `mText`，退回 `mNextView`
     * 里第一个 TextView 的文本。两者都拿不到就返回 null（= 不拦）。
     *
     * ★ 2026-12-12 审核 P0-1：targetSdk 35 下 lint 的 `BlockedPrivateApi` 会把
     *   `getDeclaredField("mText")` 判成 **fatal error**，`assembleRelease` 直接失败
     *   （`lintVitalRelease` 1 error）。这里用 `@SuppressLint` 定点抑制，**不关全局 lint**：
     *   - 为什么不改成只读 `mNextView`：Toast 视图在 attach 前 `width/height` 都是 0，
     *     `findTextViewAt` 取不到坐标 ⇒ 返回 null ⇒ 「已复制」的提示不再被拦，属于行为回退；
     *   - 运行时安全由已有 `runCatching` 兜底：字段被隐藏/改名就退回 `mNextView` 分支。
     *   抑制范围仅本方法，别的私有 API 访问仍会被 lint 抓到。
     */
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun toastText(toast: android.widget.Toast?): String? {
        if (toast == null) return null
        runCatching {
            val f = android.widget.Toast::class.java.getDeclaredField("mText")
                .apply { isAccessible = true }
            (f.get(toast) as? CharSequence)?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return runCatching {
            val f = android.widget.Toast::class.java.getDeclaredField("mNextView")
                .apply { isAccessible = true }
            val v = f.get(toast) as? View ?: return null
            val tv = findTextViewAt(v, v.width / 2, v.height / 2) ?: (v as? TextView)
            tv?.text?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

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
    private fun findTextViewAt(v: View, x: Int, y: Int): TextView? {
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
    private fun frames(): List<String> =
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
    private fun isSelfContext(ctx: Context?): Boolean = runCatching {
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
    private fun showFreeCopy(host: Context?, text: String) {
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
