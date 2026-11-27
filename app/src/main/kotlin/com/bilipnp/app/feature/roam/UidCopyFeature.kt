package com.bilipnp.app.feature.roam

import android.content.ClipData
import android.content.ClipboardManager
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 菜单项「复制UID时去掉"UID:"前缀」（参考实现 `misc/other/patch/UidCopyNoPrefixPatch`）的装钩层。
 *
 * 上游做法是**字节码级**：指纹 `UidCopyFingerprint(strings = ["UID:%s",
 * "main.space-total.uid.0.click"])`，在含 `UID:%s` 的 const-string 之后插分支，
 * 开关开启时改用 `"%s"`。LSPosed 侧改不了 const-string（宿主 dex 已编译），
 * 因此改挂在**剪贴板汇聚点**：`android.content.ClipboardManager#setPrimaryClip(ClipData)`，
 * 后置改写 —— 文本精确匹配 `UID:123456` 形态时，替换成纯数字的 ClipData 再 proceed。
 *
 * 纪律：
 * - 只在**整条**文本就是 `UID[:：]数字` 时动手（`matchEntire`），正文里出现「UID:」不动；
 * - label 原样保留，不动宿主给剪贴板写的元信息；
 * - 任何反射/取值失败 = `chain.proceed()` 原样放行，绝不吞掉一次写入；
 * - 与 [CopyGuardFeature] 的剪贴板钩**同方法不同 id**（site 90 vs site 27），
 *   HookRegistry 不会判重；两条钩各自独立生效。
 */
internal object UidCopyFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val SITE = 90

    private const val SIG = "roam.uid_copy_no_prefix(ClipboardManager.setPrimaryClip)"

    private const val GATE_OFF = "master/roam feature off or 复制UID去前缀关"

    /**
     * `UID:12345` / `UID：12345` / `uid: 12345` 这类**整条即 UID** 的剪贴板文本。
     * 捕获组 1 = 纯数字。故意不允许前后有其他字符（宁漏勿误伤正文）。
     */
    private val UID_ONLY = Regex("""^UID\s*[:：]\s*(\d{1,20})$""", RegexOption.IGNORE_CASE)

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_UID_COPY_NO_PREFIX)

    internal fun summary(): String =
        if (Prefs.bool(Prefs.K_ROAM_UID_COPY_NO_PREFIX)) {
            "复制用户 UID 时自动去掉「UID:」前缀（已开启）"
        } else {
            "复制用户 UID 时自动去掉「UID:」前缀"
        }

    /**
     * 纯函数：整条文本是 UID 时返回去掉前缀的数字，否则返回 null。
     * 抽成 internal 便于单测（[UidCopyFeature] 的钩子本身无法在 JVM 单测里跑）。
     */
    internal fun strip(text: String?): String? {
        val t = text?.trim() ?: return null
        if (t.isEmpty() || t.length > 128) return null
        return UID_ONLY.matchEntire(t)?.groupValues?.get(1)
    }

    /** 依据原 ClipData 造一条只换文本、保留 label 的新 ClipData；任何异常返回 null。 */
    internal fun rewrite(clip: ClipData?): ClipData? = runCatching {
        val src = clip ?: return null
        if (src.itemCount != 1) return null
        val item = src.getItemAt(0)
        val text = item.coerceToText(null)?.toString() ?: return null
        val stripped = strip(text) ?: return null
        val label = src.description?.label?.toString()
        ClipData.newPlainText(label, stripped)
    }.getOrNull()

    internal fun install(xp: XposedInterface, @Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, GATE_OFF)
            return
        }
        val method = runCatching {
            ClipboardManager::class.java.getDeclaredMethod("setPrimaryClip", ClipData::class.java)
        }.getOrNull()
        if (method == null) {
            register(false, false, "ClipboardManager#setPrimaryClip(ClipData) not resolvable")
            return
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val clip = chain.args.getOrNull(0) as? ClipData
                    val fixed = rewrite(clip)
                    if (fixed == null) {
                        chain.proceed()
                    } else {
                        Logger.i("roam", "uid_copy: stripped 「UID:」 prefix before clipboard write")
                        chain.proceed(arrayOf<Any?>(fixed))
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            true, armed,
            if (armed) {
                "armed on android.content.ClipboardManager#setPrimaryClip(ClipData) -> 去「UID:」前缀"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
