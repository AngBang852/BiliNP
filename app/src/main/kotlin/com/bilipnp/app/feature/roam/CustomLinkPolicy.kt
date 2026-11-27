package com.bilipnp.app.feature.roam

/**
 * 「开启自定义链接」的**纯逻辑层**（无 Android 依赖 → 可 JVM 单测）。
 *
 * ## 上游语义（逐行核对哔哩漫游 `F5` case2 + `Mg` L851-853 + `D5` L22）
 *
 * `biliroaming\Mg.java` L851-853 把设置页那一项挂上点击监听：
 * ```
 * Preference preferenceFindPreference18 = findPreference("custom_link");
 * if (preferenceFindPreference18 != null) {
 *     preferenceFindPreference18.setOnPreferenceClickListener(this);
 * }
 * ```
 * 点击后弹一个带 `EditText` 的输入框，确认按钮的监听器是 `new F5(2, editText, activity)`；
 * `biliroaming\F5.java` L57-66（case 2）：
 * ```
 * EditText editText = (EditText) this.b;
 * if (!editText.getText().toString().startsWith("bilibili://")) {
 *     C0232kc.e(12, "格式不正确");     // 只提示，不保存
 *     return;
 * }
 * Tj.q().edit().putString("custom_link", editText.getText().toString()).apply();
 * ((Mg) this.c).startActivity(new Intent("android.intent.action.VIEW",
 *         Uri.parse(Tj.q().getString("custom_link", ""))));
 * ```
 * `biliroaming\D5.java` L22：恢复默认时 `remove("custom_link")`。
 *
 * 全仓 grep 结论（重要，避免把它当成"运行时功能"重做）：
 * `"custom_link"` 只有 **4 处**命中 —— `Mg` L851（设置页取项）、`F5` L64-65（写入 + 立刻打开）、
 * `D5` L22（复位）。**没有任何运行期读取点**。
 * ⇒ 上游这一项的语义就是：**一个把 `bilibili://` 深链存下来并立即打开的快捷入口**，
 * 不是"影响宿主某处行为"的开关，所以本模块把它做成设置页的**动作行**（点一下 → 输入 → 打开），
 * 而不是装钩功能。
 *
 * ## 与上游的两处刻意偏离（各有理由，且都有单测锁定）
 *
 * 1. **scheme 大小写**：上游 `startsWith("bilibili://")` 是**大小写敏感**的，
 *    用户手打 `BiliBili://video/123` 会被判"格式不正确"。Android 的 Intent 解析
 *    对 scheme 按小写匹配，故本模块判定**大小写不敏感**，并把 scheme 归一为小写后
 *    再存/再发（其余部分一字不改）。
 * 2. **长度上限**：上游无长度限制，但本模块的配置通道有字符串值域上限
 *    （[com.bilipnp.app.core.config.Prefs] 的 1000 字符）。若不在判定层拦住，
 *    就会出现"校验通过、写入被静默丢弃"的静默失败。故这里用 **同一个 1000**，
 *    并把超限变成一条**用户看得懂的**提示。
 *
 * 另外补一条上游没有的边界：`bilibili://` **只有 scheme 没有去处**时也拒绝
 * （`startActivity` 一个空目标只会换来一个 `ActivityNotFoundException`，不如当场说清楚）。
 */
data class CustomLinkVerdict(
    /** 归一后可以拿去 `startActivity` 的链接；被拒绝时为 `null`。 */
    val url: String?,
    /** 被拒绝时的用户可读原因；通过时为 `null`。 */
    val message: String?,
) {
    val open: Boolean get() = url != null
}

object CustomLinkPolicy {

    /** 上游判定的字面前缀（`F5.java` L60）。 */
    const val SCHEME_PREFIX = "bilibili://"

    /**
     * 长度上限，**故意**与 [com.bilipnp.app.core.config.Prefs] 的字符串值域
     * 上限一致（1000）。理由见文件头「偏离 2」：判定与存储必须同一把尺子。
     */
    const val MAX_LENGTH = 1000

    const val MSG_EMPTY = "请输入链接"
    const val MSG_BAD_SCHEME = "格式不正确（只接受 bilibili:// 开头的链接）"
    const val MSG_SCHEME_ONLY = "bilibili:// 后面还要写去处，例如 bilibili://video/123"
    const val MSG_TOO_LONG = "链接过长（上限 $MAX_LENGTH 字符）"

    /** 对话框里的示例文案（不是默认值，仅提示）。 */
    const val HINT = "bilibili://video/123"

    /** 去掉首尾空白（用户从聊天里粘贴常带空格/换行）。 */
    fun normalize(raw: String?): String = raw?.trim().orEmpty()

    /** scheme 归一为小写，其余原样。 */
    private fun lowercaseScheme(text: String): String =
        SCHEME_PREFIX + text.substring(SCHEME_PREFIX.length)

    /**
     * 单次判定的**唯一契约**（真值表由 [CustomLinkPolicyTest] 逐格锁定）。
     *
     * 判定顺序：空 → 前缀（大小写不敏感）→ 只有 scheme → 过长 → 通过。
     * ```
     * startsWith("bilibili://") ↔ F5.java L60（本模块改为忽略大小写，见文件头偏离 1）
     * MAX_LENGTH               ↔ 本模块新增（见文件头偏离 2）
     * ```
     */
    fun validate(raw: String?): CustomLinkVerdict {
        val text = normalize(raw)
        if (text.isEmpty()) return CustomLinkVerdict(null, MSG_EMPTY)
        if (!text.regionMatches(0, SCHEME_PREFIX, 0, SCHEME_PREFIX.length, ignoreCase = true)) {
            return CustomLinkVerdict(null, MSG_BAD_SCHEME)
        }
        val normalized = lowercaseScheme(text)
        if (normalized.length <= SCHEME_PREFIX.length) return CustomLinkVerdict(null, MSG_SCHEME_ONLY)
        if (normalized.length > MAX_LENGTH) return CustomLinkVerdict(null, MSG_TOO_LONG)
        return CustomLinkVerdict(normalized, null)
    }

    /** 设置页那一行的摘要：当前值 / 未设置。 */
    fun summary(stored: String?): String {
        val value = normalize(stored)
        return if (value.isEmpty()) {
            "点一下填一条 bilibili:// 链接并立即打开（当前未设置）"
        } else {
            "点一下填一条 bilibili:// 链接并立即打开（当前：$value）"
        }
    }

    /** 逐字段可读日志（真机核对时按这一行判因果，不要猜）。 */
    fun describe(verdict: CustomLinkVerdict): String =
        "custom_link open=${verdict.open} reason=${verdict.message ?: "ok"} len=${verdict.url?.length ?: 0}"
}
