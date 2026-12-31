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


    // 2026-12-31 审核修复（P2-2）：长按自由复制/剪贴板簇整体搬到 CopyGuardCopy.kt，下面为入边名字的薄委托 / 别名。
    private const val F = CopyGuardCopy.F
    internal const val SIG_CLIPBOARD = CopyGuardCopy.SIG_CLIPBOARD
    internal const val SITE_CLIPBOARD = CopyGuardCopy.SITE_CLIPBOARD

    private var recentActivity
        get() = CopyGuardCopy.recentActivity
        set(v) { CopyGuardCopy.recentActivity = v }

    private var lastSwallowAt
        get() = CopyGuardCopy.lastSwallowAt
        set(v) { CopyGuardCopy.lastSwallowAt = v }

    private var freeCopyDialog
        get() = CopyGuardCopy.freeCopyDialog
        set(v) { CopyGuardCopy.freeCopyDialog = v }

    private fun enabled(): Boolean = CopyGuardCopy.enabled()

    private fun markLongPress() = CopyGuardCopy.markLongPress()

    private fun consumeLongPress() = CopyGuardCopy.consumeLongPress()

    private fun longPressAgeMs(): Long = CopyGuardCopy.longPressAgeMs()

    private fun frames(): List<String> = CopyGuardCopy.frames()

    private fun isSelfContext(ctx: Context?): Boolean = CopyGuardCopy.isSelfContext(ctx)

    internal fun selectedText(view: TextView): String? = CopyGuardCopy.selectedText(view)

    private fun showFreeCopy(host: Context?, text: String) = CopyGuardCopy.showFreeCopy(host, text)

    private fun findTextViewAt(v: View, x: Int, y: Int): TextView? = CopyGuardCopy.findTextViewAt(v, x, y)

    private fun installClipboardHook(xp: IHookBridge) = CopyGuardCopy.installClipboardHook(xp)

    private fun installTextLongPressHook(xp: IHookBridge) = CopyGuardCopy.installTextLongPressHook(xp)

    private fun installActivityLongPressHook(xp: IHookBridge) = CopyGuardCopy.installActivityLongPressHook(xp)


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
    internal const val SIG_COMMENT3_LONG_PRESS = "roam.copy_guard(comment3 holder tuu/vuu/muu#onLongClick)"

    /** 视频简介 section 的复制动作宿主类（7.4.0 混淆名 `m`，升级后 MISS 如实登记）。 */
    private const val CLS_DESC_SECTION = "tv.danmaku.bili.ui.video.section.info.m"

    /** 简介复制动作方法名（dex 13843，类内唯一 (Z,String)V）。 */
    private const val M_DESC_COPY = "Q2"

    /** 评论2 长按监听类（`onLongClick` 是接口方法名，跨版本稳定；类名 7.4.0 混淆 `i`）。 */
    private const val CLS_COMMENT_LONG = "com.bilibili.app.comm.comment2.phoenix.view.i"

    /** 9.21 评论长按 listener（dex 实测 `Lxiv; implements View.OnLongClickListener`）。 */
    private const val CLS_COMMENT_LONG_921 = "xiv"

    internal const val SIG_TEXT_MENU = "roam.copy_guard(TextView.onTextContextMenuItem)"
    internal const val SIG_ACTIVITY = "roam.copy_guard(Activity.onResume host)"

    internal const val ANDROID_ID_COPY = 16908321

    private const val TOAST_SUPPRESS_WINDOW_MS = 2_500L

    // 开关读取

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
        // 9.26：同一 listener 改名 `fyw`（字段 b=CommentMessageWidget）。
        // 9.25：同一 listener 改名为 `ruw`（字段 b=CommentMessageWidget，构造器 (ql62, CommentMessageWidget)）。
        val cls = listOf("fyw", "ruw", "j5w", CLS_COMMENT_LONG).firstNotNullOfOrNull { name ->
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
        //   旧的 xiv 回退。9.25：j5w → ruw（字段 b=CommentMessageWidget）。9.26：ruw → fyw。
        val cls = listOf("fyw", "ruw", "j5w", CLS_COMMENT_LONG_921).firstNotNullOfOrNull { name ->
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
        // 9.26：四个 listener 改名为 vlw / o9w / i9w / a9w（同样的 5 字段结构：CommentContentRichTextHandler +
        //   CommentItem + y9w + int；9.25 的 e6w/k6w/q6w 已被 R8 复用为普通 lambda，isAssignableFrom 会跳过）。
        // 9.25：三个 listener 改名为 e6w / k6w / q6w（同样的 5 字段结构；etv 已不在），
        //   逐个试，命中就挂；旧名留作回退。
        for (clsName in listOf("vlw", "o9w", "i9w", "a9w", "e6w", "k6w", "q6w", "igv", "qgv", "wgv", "etv", "tuu", "vuu", "muu")) {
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
}
