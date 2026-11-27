package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 菜单项「文本折叠控制」（参考实现 `misc/other/patch/TextFoldPatch.kt` +
 * `misc/other/TextFoldFragment`）的装钩层。
 *
 * 上游是**字节码级**注入四处：
 * 1. `ReplyControl;->getMaxLine()J` —— 倒数第二条指令前插 `getCommentMaxLines`；
 * 2. `EllipsizingTextView;->setMaxLines(I)V` —— 第 0 条指令前插 `getDynMaxLines`；
 * 3. `EllipsizingTextView;-><init>(3 参)` —— 找 `const/4 0x4` 之后的第一个 `IPUT`
 *    （maxLines 字段）末尾再补一次 `getDynMaxLines`；
 * 4. `EllipsizingTextView;->setLineToAllCount(I)V` —— 第 0 条指令前插 `getDynLinesToAll`。
 *
 * LSPosed 侧只能复刻 ①②④（③ 是构造器内的常量改写，运行期看不到那一条 `const/4`）。
 * ③ 的实际影响：`EllipsizingTextView` 用默认值 4 构造出来时不会被改写，但宿主随后
 * 调 `setMaxLines` 仍会被 ② 拦下 —— 属**部分覆盖**，已在 [HookRegistry] 的 reason 里写明。
 *
 * 纪律：
 * - 三个开关的值**等于宿主默认值（6 / 4 / 10）即不介入**，原值/原参透传；
 * - `setMaxLines` 只在原值恰为 4 时覆盖（对齐上游 `getDynMaxLines` 的前置条件）；
 * - 取不到类/方法 = 记 `resolved=false` 并跳过，绝不抛异常；
 * - 任何反射异常都走 `PROTECTIVE` 异常模式，失败即原样 proceed。
 */
internal object TextFoldFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val SITE_COMMENT = 91

    private const val SITE_DYN_LINES = 92

    private const val SITE_DYN_ALL = 93

    private const val SIG_COMMENT = "roam.text_fold.comment(ReplyControl.getMaxLine)"

    private const val SIG_DYN_LINES = "roam.text_fold.dyn_lines(EllipsizingTextView.setMaxLines)"

    private const val SIG_DYN_ALL = "roam.text_fold.dyn_all(EllipsizingTextView.setLineToAllCount)"

    private const val REPLY_CONTROL = "com.bapis.bilibili.main.community.reply.v1.ReplyControl"

    private const val ELLIPSIZING = "com.bilibili.bplus.followingcard.widget.EllipsizingTextView"

    private const val GATE_OFF = "master/roam feature off"

    internal fun enabled(): Boolean = RoamFeature.enabled()

    /** 三项当前配置值（缺省 = 宿主默认 = 不介入）。 */
    internal fun commentMaxLines(): Int =
        Prefs.int(Prefs.K_ROAM_TEXT_FOLD_COMMENT_MAX_LINES, TextFoldPolicy.DEF_COMMENT_MAX_LINES)

    internal fun dynMaxLines(): Int =
        Prefs.int(Prefs.K_ROAM_TEXT_FOLD_DYN_MAX_LINES, TextFoldPolicy.DEF_DYN_MAX_LINES)

    internal fun dynLinesToAll(): Int =
        Prefs.int(Prefs.K_ROAM_TEXT_FOLD_DYN_LINES_TO_ALL, TextFoldPolicy.DEF_DYN_LINES_TO_ALL)

    internal fun summary(): String =
        "评论 ${commentMaxLines()} 行 · 动态 ${dynMaxLines()} 行 · 展开阈值 ${dynLinesToAll()}"

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(SITE_COMMENT, SIG_COMMENT, false, false, GATE_OFF)
            register(SITE_DYN_LINES, SIG_DYN_LINES, false, false, GATE_OFF)
            register(SITE_DYN_ALL, SIG_DYN_ALL, false, false, GATE_OFF)
            return
        }
        hookCommentMaxLines(xp, cl)
        val dynClass = hookDynMaxLines(xp, cl)
        hookDynLinesToAll(xp, dynClass)
    }

    /** ① `ReplyControl#getMaxLine()J` —— 改返回值。 */
    private fun hookCommentMaxLines(xp: XposedInterface, cl: ClassLoader) {
        val configured = commentMaxLines()
        if (configured == TextFoldPolicy.DEF_COMMENT_MAX_LINES) {
            register(SITE_COMMENT, SIG_COMMENT, true, false, "评论行数=宿主默认 6，不介入")
            return
        }
        val method = runCatching {
            Class.forName(REPLY_CONTROL, false, cl).getDeclaredMethod("getMaxLine")
        }.getOrNull()
        if (method == null) {
            register(SITE_COMMENT, SIG_COMMENT, false, false, "$REPLY_CONTROL#getMaxLine() not resolvable")
            return
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_COMMENT, SIG_COMMENT))
                .intercept { chain ->
                    val original = chain.proceed() ?: return@intercept null
                    val value = (original as? Number)?.toLong() ?: return@intercept original
                    val fixed = TextFoldPolicy.commentMaxLines(value, configured)
                    if (fixed == value) original else fixed
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            SITE_COMMENT, SIG_COMMENT,
            true, armed,
            if (armed) {
                "armed on $REPLY_CONTROL#getMaxLine() -> 评论最大行数 $configured"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** ② `EllipsizingTextView#setMaxLines(I)V` —— 改实参。返回已解析的类供 ④ 复用（可能为 null）。 */
    private fun hookDynMaxLines(xp: XposedInterface, cl: ClassLoader): Class<*>? {
        val cls = runCatching { Class.forName(ELLIPSIZING, false, cl) }.getOrNull()
        val configured = dynMaxLines()
        if (cls == null) {
            register(SITE_DYN_LINES, SIG_DYN_LINES, false, false, "$ELLIPSIZING not found on host")
            register(SITE_DYN_ALL, SIG_DYN_ALL, false, false, "$ELLIPSIZING not found on host")
            return null
        }
        if (configured == TextFoldPolicy.DEF_DYN_MAX_LINES) {
            register(SITE_DYN_LINES, SIG_DYN_LINES, true, false, "动态行数=宿主默认 4，不介入")
            return cls
        }
        val method = runCatching {
            cls.getDeclaredMethod("setMaxLines", Int::class.javaPrimitiveType)
        }.getOrNull()
        if (method == null) {
            register(SITE_DYN_LINES, SIG_DYN_LINES, false, false, "$ELLIPSIZING#setMaxLines(int) not resolvable")
            return cls
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_DYN_LINES, SIG_DYN_LINES))
                .intercept { chain ->
                    val original = (chain.args.getOrNull(0) as? Number)?.toInt()
                    if (original == null) {
                        chain.proceed()
                    } else {
                        val fixed = TextFoldPolicy.dynMaxLines(original, configured)
                        if (fixed == original) chain.proceed() else chain.proceed(arrayOf<Any?>(fixed))
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            SITE_DYN_LINES, SIG_DYN_LINES,
            true, armed,
            if (armed) {
                "armed on $ELLIPSIZING#setMaxLines(int) -> 动态最大行数 $configured（仅覆盖原值为 4 的实例）"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
        return cls
    }

    /**
     * ④ `EllipsizingTextView#setLineToAllCount(I)V` —— 改实参。
     * 上游用指令形状（`IGET/IF_LTZ/IF_LE/IGET_OBJECT/RETURN_OBJECT/…`）定位，运行期只能按
     * 「单 int 形参 + 名字含 LinesToAll」扫描，接受 `setLineToAllCount` / `setLinesToAllCount`
     * 之类命名差异。
     */
    private fun hookDynLinesToAll(xp: XposedInterface, cls: Class<*>?) {
        val configured = dynLinesToAll()
        if (cls == null) return
        if (configured == TextFoldPolicy.DEF_DYN_LINES_TO_ALL) {
            register(SITE_DYN_ALL, SIG_DYN_ALL, true, false, "展开阈值=宿主默认 10，不介入")
            return
        }
        val method = runCatching { cls.declaredMethods }.getOrNull()?.firstOrNull { m ->
            m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                m.name.contains("LinesToAll", ignoreCase = true)
        }
        if (method == null) {
            register(
                SITE_DYN_ALL, SIG_DYN_ALL, false, false,
                "no single-int method containing 'LinesToAll' on $ELLIPSIZING (上游按指令形状定位，运行期不可复刻)",
            )
            return
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_DYN_ALL, SIG_DYN_ALL))
                .intercept { chain ->
                    val original = (chain.args.getOrNull(0) as? Number)?.toInt()
                    if (original == null) {
                        chain.proceed()
                    } else {
                        val fixed = TextFoldPolicy.dynLinesToAll(original, configured)
                        if (fixed == original) chain.proceed() else chain.proceed(arrayOf<Any?>(fixed))
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        if (armed) Logger.i("roam", "text_fold: linesToAll hooked on $ELLIPSIZING#${method.name}(int)")
        register(
            SITE_DYN_ALL, SIG_DYN_ALL,
            true, armed,
            if (armed) {
                "armed on $ELLIPSIZING#${method.name}(int) -> 展开阈值 $configured"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun register(siteIndex: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, siteIndex, sig, resolved, armed, reason)
    }
}
