package com.bilipnp.app.feature.roam

import android.graphics.Color

/**
 * 自定义主题色（上游键 `custom_theme`）。
 *
 * ## 上游语义（逐行核对）
 *
 * 上游这一项做的**不是**给界面染色，而是**换掉「我的」页面里那个入口**：
 * `biliroaming\C0012ab.java:254-270` 造一个 `AccountMine$GarbEntrance` 实例、把
 * `uri` 设成 `"activity://navigation/theme/"`、再塞回 `AccountMine.garbEntrance`，
 * 于是「我的」页那个挂件位变成「主题商店」入口；`Mg.java:991` 只是设置页的行。
 * 另外 `C0161h6.java` 尾部还挂了一道框架级兜底：`android.util.SparseArray#get(int,Object)`。
 *
 * ## 7.4.0 实测（本模块据此实现）
 *
 * - `activity://navigation/theme/` 在 classes2.dex 是 BLRouter 生成路由（launcher `tv.danmaku.bili.ui.theme.k`）；
 *   在 classes9.dex 是「我的」页入口点击的目标
 *   （`HomeUserCenterFragment.smali:10228`，方法 `Dt(Z)V`：字段 `r` 为空/断网才走该路由，
 *   否则走 `bilibili://user_center/theme_store_web_container`）。
 * - `AccountMine.garbEntrance`（`AccountMine.smali:164`）类型 `AccountMine$GarbEntrance` 只有
 *   `icon/title/uri` 三个 String + `isValid()Z`（uri 非空），纯 bean（fastjson 填充），
 *   消费链 `HomeUserCenterFragment.Gt(AccountMine,Z)`（:1428）→ 私有 `Nt(GarbEntrance)`（:2256）。
 * - 取色面（classes10.dex `tv.danmaku.bili.ui.theme.a`）：`l:SparseArray<int[]>`（id → 四槽位颜色数组）、
 *   取色器 `d(I)I` / `e(I)I` / `f(I)I` / `g(I)I`（分别取该数组下标 0..3）。
 *
 * ## 本模块的实现与刻意偏离
 *
 * 1. **不做入口注入**：上游把「我的」页挂件改成主题商店入口 —— 但上游自己对
 *    `Build.VERSION`（`f1() < 7480200`，即主题商店 H5 上线前）是**把 garbEntrance 置 null** 的，
 *    而 7.4.0 = 7040300 正落在该分支；照抄反而会把一个上游认为不可用的入口塞进去。
 * 2. **做取色覆盖**：把 `theme.a` 四个取色器的返回值替换成用户颜色 —— 这是「自定义主题色」这个词
 *    在 7.4.0 上**唯一实际可见**的落点（宿主主题色表是动态主题的真正色源）。
 * 3. **四个槽位同色**：四个下标的具体语义（主色/辅色/容器/反色）静态无法逐一定名，
 *    故统一替换为同一颜色；因此界面主色族会趋于统一（有意为之，非缺陷）。
 * 4. **默认关 + 只收 #RRGGBB / #AARRGGBB**：颜色解析失败时不装钩、不改任何返回值。
 */
internal object ThemeColorPolicy {
    /** 上游键名，仅作审计取证。 */
    internal const val UPSTREAM_KEY = "custom_theme"
    internal const val UPSTREAM_ROUTE = "activity://navigation/theme/"

    internal const val HOST_CLASS = "tv.danmaku.bili.ui.theme.a"

    /** 取色器方法名（`theme.a` 的 `d/e/f/g`，各取颜色数组的一个槽位）。 */
    internal val GETTERS = listOf("d", "e", "f", "g")

    internal const val SIG = "roam.custom_theme(theme.a color getters)"

    /** 关闭值（空串 = 跟随宿主主题色）。 */
    internal const val OFF_VALUE = ""

    internal enum class ColorVerdict { OK, OFF, BAD }

    /**
     * 解析颜色：[raw] 支持 `#RRGGBB`、`#AARRGGBB`、`RRGGBB`、`AARRGGBB`（大小写不限、允许前后空白）。
     * 空 → [ColorVerdict.OFF]；格式错 → [ColorVerdict.BAD]。
     */
    internal fun parse(raw: String?): ColorVerdict = when (argbOf(raw)) {
        null -> if (raw.isNullOrBlank()) ColorVerdict.OFF else ColorVerdict.BAD
        else -> ColorVerdict.OK
    }

    /**
     * 颜色 → ARGB int；六位自动补不透明 alpha（与 `Color.parseColor("#RRGGBB")` 同语义）。
     * 非法或空 → null。
     */
    internal fun argbOf(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val hex = text.removePrefix("#")
        if (hex.length != 6 && hex.length != 8) return null
        if (!hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        val value = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) (0xFF000000L or value).toInt() else value.toInt()
    }

    /** 是否要改写返回值：开关开 + 颜色合法。 */
    internal fun overrideTo(enabled: Boolean, raw: String?): Int? =
        if (!enabled) null else argbOf(raw)

    /** 只记状态与槽位数量，不记颜色之外的信息。 */
    internal fun describe(enabled: Boolean, raw: String?, hostFound: Boolean): String {
        val state = when {
            !enabled -> "off"
            parse(raw) == ColorVerdict.OFF -> "unset"
            parse(raw) == ColorVerdict.BAD -> "bad-color"
            hostFound -> "armed"
            else -> "host-missing"
        }
        return "theme_color state=$state slots=${GETTERS.size}"
    }

    internal const val MSG_BAD_COLOR = "颜色格式不对：写 #RRGGBB 或 #AARRGGBB，例如 #FB7299"
    internal const val MSG_SAVED = "已保存，重启宿主后生效"
    internal const val MSG_CLEARED = "已清除，跟随宿主主题色"
}
