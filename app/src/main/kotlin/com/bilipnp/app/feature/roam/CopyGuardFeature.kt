package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 复制治理（2026-12-03 合并为单开关「长按自由复制」）。
 *
 * ## 语义
 * 开关开：长按文本复制时**吞掉原剪贴板写入**，并弹「自由复制内容」对话框
 * （`setTextIsSelectable(true)`，用户想复制哪段就选哪段）。
 * 开关关：零动作，宿主行为原样。
 *
 * ## 上游语义（逐条核对哔哩漫游源码）
 * - `comment_copy`（去除长按复制）＝ 静默吞掉，减少误触；
 * - `comment_copy_enhance`（长按自由复制）＝ 吞掉后弹自由复制框；
 * - `copy_comment`（评论自由复制）＝ 复制后弹框。
 * 用户把前两项合并成「长按自由复制」：只保留「吞掉 + 弹框」，不再提供静默拦截形态。
 *
 * ## 7.4.0 现实与等价重建（本文件的核心决策）
 * | 上游锚 | 7.4.0 状况 | 本模块锚 |
 * |---|---|---|
 * | `CommentMoreMenuItemHolder#y3` | **不存在**：18 个 dex 全量字节扫描 `CommentMoreMenuItemHolder`/`comment3` 均 0 命中 | 改钩剪贴板汇聚点 |
 * | 7 组槽位类 + `onLongClick` | 槽位表是上游自己的版本映射，7.4.0 类名/方法名对不上 | 改钩剪贴板汇聚点 |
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
 * - site28 只钩 `TextView` 自己声明的实现：**子类 override 拦不到**。7.4.0 的评论/动态
 *   长按多走 App 自己的菜单（不经过平台选择菜单），所以真正生效的是 site27；
 *   site28 是"平台选择路径"的精确补网，命中即最准（能拿到选中区间）。
 * - site27 依赖调用栈分类（[CopyGuardPolicy.classify]），分类表来自 7.4.0 指令级剪贴板
 *   写入点实测；**表中没有的来源一律放行**（宁可少管，不可误伤）。
 * - 无 Activity 可弹框时**只拦截不弹框**（并记日志），不伪造一个看不见的 UI。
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
     * 菜单仍会弹；上游 `comment_copy` 的真实语义是「长按直接吞掉 / 弹自由复制框」，
     * 需要 hook 在**动作方法/长按监听**上。dex 证据（dataset-1 = 7.4.0 base.apk）：
     * - 简介：`tv.danmaku.bili.ui.video.section.info.m#Q2(Z,String)V`（method_idx 13843，
     *   类内唯一）= 上游 `DescCopyFingerprint` 同形（"clipboard"+"text" → ClipData.newPlainText
     *   → setPrimaryClip + toast），Z=isBv、String=desc 正文；
     * - 评论：`com.bilibili.app.comm.comment2.phoenix.view.i#onLongClick(View)Z`（method_idx
     *   6543，CommentCopyNewFingerprint 的 identity 类型 `CommentMessageWidget` 在 7.4.0 在位；
     *   链路 onLongClick → Widget.a3 → d3 → command）。
     */
    internal const val SITE_DESC_COPY = 143
    internal const val SITE_COMMENT_LONG = 144

    /** 9.21 评论长按入口（`CommentMessageWidget` 构造时设置的 listener）。 */
    internal const val SITE_COMMENT_LONG_921 = 145

    internal const val SIG_DESC_COPY = "roam.copy_guard(video.section.info.m#Q2 desc-copy)"
    internal const val SIG_COMMENT_LONG = "roam.copy_guard(comment2 phoenix view.i#onLongClick)"
    internal const val SIG_COMMENT_LONG_921 = "roam.copy_guard(9.21 CommentMessageWidget long-click listener)"

    /** 视频简介 section 的复制动作宿主类（7.4.0 混淆名 `m`，升级后 MISS 如实登记）。 */
    private const val CLS_DESC_SECTION = "tv.danmaku.bili.ui.video.section.info.m"

    /** 简介复制动作方法名（dex 13843，类内唯一 (Z,String)V）。 */
    private const val M_DESC_COPY = "Q2"

    /** 评论2 长按监听类（`onLongClick` 是接口方法名，跨版本稳定；类名 7.4.0 混淆 `i`）。 */
    private const val CLS_COMMENT_LONG = "com.bilibili.app.comm.comment2.phoenix.view.i"

    /** 9.21 评论长按 listener（dex 实测 `Lxiv; implements View.OnLongClickListener`）。 */
    private const val CLS_COMMENT_LONG_921 = "xiv"

    /** 评论文本 view 的资源 id 名（上游 `onCommentLongClick` 同款）。 */
    private const val COMMENT_TEXT_ID = "comment_message"

    internal const val SIG_CLIPBOARD = "roam.copy_guard(ClipboardManager.setPrimaryClip)"
    internal const val SIG_TEXT_MENU = "roam.copy_guard(TextView.onTextContextMenuItem)"
    internal const val SIG_ACTIVITY = "roam.copy_guard(Activity.onResume host)"

    /** `android.R.id.copy`（API 11+ 稳定值 16908321）。 */
    internal const val ANDROID_ID_COPY = 16908321

    /** 自由复制框「复制全部」写入剪贴板的 label —— 作为自噬信号（非栈判定，F1 修正）。 */
    internal const val SELF_CLIP_LABEL = "bilipnp-free-copy"

    /** 只用于"当前 Activity"的弱引用；不做任何强持有。 */
    @Volatile
    private var recentActivity: WeakReference<Activity>? = null

    /** 同一时刻只允许一个自由复制框（长按会被连点，框会叠）。 */
    private val dialogOpen = AtomicBoolean(false)

    // ------------------------------------------------------------------ 开关读取

    /** 单开关：长按自由复制（默认关，BLOCKER-3：装上即无行为变化）。 */
    private fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_COMMENT_COPY_ENHANCE)

    // ------------------------------------------------------------------ 安装

    fun install(xp: XposedInterface, cl: ClassLoader) {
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
        Logger.i("roam", "copy_guard state free_copy=${enabled()}")
        Logger.i("roam", HookRegistry.report())
    }

    private fun registerAll(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE_CLIPBOARD, SIG_CLIPBOARD, resolved, armed, reason)
        HookRegistry.register(F, SITE_TEXT_MENU, SIG_TEXT_MENU, resolved, armed, reason)
        HookRegistry.register(F, SITE_ACTIVITY, SIG_ACTIVITY, resolved, armed, reason)
    }

    // ------------------------------------------------------------------ site29

    /**
     * 当前 Activity 跟踪。**只为弹框宿主存在**，不参与任何判定。
     * 钩 `android.app.Activity#onResume`：宿主绝大多数 Activity 都会 `super.onResume()`，
     * 因此这条路径足以拿到"前台页面"；拿不到就退化为"只拦截、不弹框"。
     */
    private fun installActivityTracking(xp: XposedInterface) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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

    // ------------------------------------------------------------------ site27

    private fun installClipboardHook(xp: XposedInterface) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_CLIPBOARD, SIG_CLIPBOARD))
                .intercept { chain ->
                    val clip = chain.args.getOrNull(0) as? ClipData
                    // 自噬信号（F1 修正）：本模块自己写的剪贴板（label = bilipnp-free-copy）直接放行，
                    // 不走 classify/decide —— 栈判自噬已废弃（拦截器 lambda 恒在栈里 → 恒 SELF → 恒放行 → 功能失效）。
                    if (isSelfClip(clip)) return@intercept chain.proceed()
                    val text = clipboardText(clip)
                    val origin = CopyGuardPolicy.classify(frames())
                    val decision = CopyGuardPolicy.decide(
                        enabled = enabled(),
                        origin = origin,
                        text = text,
                    )
                    when {
                        decision.swallow -> {
                            Logger.d("roam", "copy_guard clipboard ${CopyGuardPolicy.describe(origin, decision)}")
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

    // ------------------------------------------------------------------ site28

    private fun installTextMenuHook(xp: XposedInterface) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TEXT_MENU, SIG_TEXT_MENU))
                .intercept { chain ->
                    val id = chain.args.getOrNull(0) as? Int
                    val view = chain.thisObject as? TextView
                    if (id != ANDROID_ID_COPY || view == null) {
                        return@intercept chain.proceed()
                    }
                    // F4 修正：本模块自己的 TextView（自由复制框正文等）直接放行。
                    // view.context 属于本模块包名时放行；自由复制框正打开时也放行（框内正文长按选择）。
                    if (isSelfContext(view.context) || dialogOpen.get()) return@intercept chain.proceed()
                    val text = selectedText(view)
                    val origin = CopyGuardPolicy.classify(frames())
                    val decision = CopyGuardPolicy.decide(
                        enabled = enabled(),
                        origin = origin,
                        text = text,
                    )
                    when {
                        decision.swallow -> {
                            Logger.d("roam", "copy_guard textmenu ${CopyGuardPolicy.describe(origin, decision)}")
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

    // ------------------------------------------------------------------ site143/144（t3）

    /**
     * 视频简介复制动作（dex 13843）：宿主简介区「复制」菜单项的处理器，
     * 方法体 = `ClipData.newPlainText("text", desc)` → `setPrimaryClip` + toast。
     * 上游 `DescCopyFingerprint` 的运行期等价（方法头插桩 → before 判定）：
     * 开关开 → **不 proceed**（复制不发生、toast 也不弹）+ 弹「自由复制内容」框
     * （正文 = 参数 desc）；开关关 → 原样放行。
     */
    private fun installDescCopyHook(xp: XposedInterface, cl: ClassLoader) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
     * 开关开 → 从 view 里取评论文本（`comment_message` id → TextView，取不到退
     * view 树最长 TextView），弹「自由复制内容」框，返回 true（长按菜单不弹）；
     * 开关关 → proceed 原样（BLOCKER-3）。
     */
    private fun installCommentLongClickHook(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(CLS_COMMENT_LONG, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG, SIG_COMMENT_LONG, false, false,
                "$CLS_COMMENT_LONG not found on host（宿主改版？）")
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_COMMENT_LONG, SIG_COMMENT_LONG))
                .intercept { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val view = chain.args.getOrNull(0) as? View
                    val text = commentTextOf(view)
                    Logger.d("roam", "copy_guard comment long-click -> free-copy dialog (len=${text?.length})")
                    showFreeCopy(host = view?.context, text = text.orEmpty())
                    true
                }
            true
        }.getOrElse {
            Logger.w("roam", "copy_guard comment hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_COMMENT_LONG, SIG_COMMENT_LONG, true, armed,
            reason = if (armed) "comment2 long-click guarded (menu suppressed / free-copy dialog)"
            else "hook() rejected by framework",
        )
    }

    /**
     * 9.21 评论长按入口：`CommentMessageWidget` 构造时 `setOnLongClickListener(new xiv())`。
     *
     * 9.21 已没有 7.4.0 的 `comment2.phoenix.view.i`；当前 9.21.0 的 listener 是 `Lxiv;`
     * （dex 实测：`xiv implements View.OnLongClickListener`，`onLongClick(View)Z`）。
     * 与 7.4.0 的 `i` 一样，混淆名只对当前版本成立；MISS 时如实登记，不静默。
     */
    private fun installCommentLongClick921(xp: XposedInterface, cl: ClassLoader) {
        val sig = SIG_COMMENT_LONG_921
        val cls = runCatching { Class.forName(CLS_COMMENT_LONG_921, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE_COMMENT_LONG_921, sig, false, false,
                "$CLS_COMMENT_LONG_921 not found on host")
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_COMMENT_LONG_921, sig))
                .intercept { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val view = chain.args.getOrNull(0) as? View
                    val text = commentTextOf(view)
                    if (text.isNullOrEmpty()) return@intercept chain.proceed()
                    Logger.d("roam", "copy_guard comment long-click 9.21 -> free-copy dialog (len=${text.length})")
                    showFreeCopy(host = view?.context, text = text)
                    true
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, SITE_COMMENT_LONG_921, sig, true, ok,
            reason = if (ok) "$CLS_COMMENT_LONG_921#onLongClick -> free-copy dialog"
            else "hook() rejected by framework")
    }

    /**
     * 从长按的 view 取评论文本：优先宿主 `comment_message` id 的 TextView
     * （`getIdentifier` 安全试探，DialogTheme.kt 同款；拿不到退 view 树最长 TextView）。
     */
    private fun commentTextOf(view: View?): String? {
        if (view == null) return null
        runCatching {
            val id = view.resources.getIdentifier(COMMENT_TEXT_ID, "id", view.context.packageName)
            if (id != 0) {
                val tv = view.findViewById<TextView>(id)
                if (tv != null && !tv.text.isNullOrBlank()) return tv.text.toString()
            }
        }
        // 兜底：view 树里最长的 TextView 文本（评论正文一般是 widget 里最长的）
        val best = StringBuilder()
        runCatching {
            val stack = ArrayDeque<View>()
            stack.addLast(view)
            while (stack.isNotEmpty()) {
                val v = stack.removeFirst()
                if (v is TextView && v.text != null && v.text.length > best.length) {
                    best.setLength(0)
                    best.append(v.text)
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) stack.addLast(v.getChildAt(i))
                }
            }
        }
        return best.toString().takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ 取值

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

    /** 剪贴板正文：`Item#text` 优先（不需要 Context），退回 `uri`（不 coerce，避免额外 IO）。 */
    internal fun clipboardText(clip: ClipData?): String? {
        if (clip == null) return null
        return runCatching { clip.getItemAt(0)?.text?.toString() }.getOrNull()
            ?: runCatching { clip.getItemAt(0)?.uri?.toString() }.getOrNull()
    }

    /** 选中文本优先，无选区则整段文本（对齐上游 `AbstractC0550z1.E(textView, CharSequence.class)` 的取文语义）。 */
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

    // ------------------------------------------------------------------ 自由复制框

    private fun resolveActivity(host: Context?): Activity? {
        var ctx: Context? = host
        var guard = 0
        while (ctx != null && ctx !is Activity && guard < 8) {
            ctx = (ctx as? android.content.ContextWrapper)?.baseContext
            guard++
        }
        val fromHost = ctx as? Activity
        if (fromHost != null && !fromHost.isFinishing) return fromHost
        val tracked = recentActivity?.get()
        return tracked?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    /**
     * 自由复制框（对齐上游 `K5.d()`）：标题「自由复制内容」+ 可自由选择的正文 +
     * 「复制全部」（**写剪贴板时 label = [SELF_CLIP_LABEL] → 钩子读 label 直接放行**，
     * 不会自己吞掉自己；F1 修正后自噬信号改为非栈判定）。
     */
    private fun showFreeCopy(host: Context?, text: String) {
        if (text.isEmpty()) return
        val activity = resolveActivity(host)
        if (activity == null) {
            Logger.d("roam", "copy_guard dialog skipped: no host activity")
            return
        }
        if (!dialogOpen.compareAndSet(false, true)) {
            Logger.d("roam", "copy_guard dialog skipped: already open")
            return
        }
        Handler(Looper.getMainLooper()).post {
            runCatching {
                // 主题统一走 core/util/DialogTheme.kt（F19：此前三个文件各抄一份）。
                val dialog = AlertDialog.Builder(activity, dialogThemeOf(activity))
                    .setTitle(CopyGuardPolicy.DIALOG_TITLE)
                    .setMessage(text)
                    .setPositiveButton(CopyGuardPolicy.BUTTON_COPY_ALL) { _, _ -> writeClipboard(activity, text) }
                    .setNegativeButton(CopyGuardPolicy.BUTTON_CLOSE, null)
                    .setOnDismissListener { dialogOpen.set(false) }
                    .create()
                dialog.setOnShowListener {
                    runCatching {
                        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
                    }
                }
                dialog.show()
            }.onFailure {
                dialogOpen.set(false)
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
