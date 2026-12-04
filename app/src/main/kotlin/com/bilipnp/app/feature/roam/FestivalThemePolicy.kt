package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject

/**
 * 「禁用节日主题」的**纯逻辑层**（无 Android 依赖 → 可 JVM 单测）。
 *
 * ## 语义来源：漫游X 整合包的实际实现（逆向取证）
 *
 * 不是猜的。`逆向/哔哩哔哩/逆向工作区/bb_show_dec` 里（整合包 `Bili-v8.99.0-x1.27.4@bb_show`，
 * 模块基线 BiliRoamingX + 自研 `kofua` 包）：
 *
 * - 设置项：`kofua/lp.smali` 第 3889 行 `const-string "disable_comm_skin"`，
 *   紧跟在 `skin`（启用自制主题）之后，类型是布尔开关 `kofua.u5`；
 * - 资源文案：`res/values/strings.xml`
 *   - `biliroaming_disable_comm_skin_title` = 「禁用节日主题」
 *   - `biliroaming_disable_comm_skin_summary` = 「启用自制主题后会默认禁用节日主题」
 * - 实现（`kofua/g4.smali` 第 3024 行起）：
 *   ```
 *   JSONObject data = json.optJSONObject("data");
 *   if (data == null) return json;
 *   if (Settings.disable_comm_skin) {
 *       data.remove("common_equip");     // ← 就这一句
 *   }
 *   ```
 *   另一处（第 13164 行）在 `/x/v2/space?` 的 switch 分支里做同样的判断。
 *
 * 也就是说：B站 的「节日主题」在客户端是接口里的 **`data.common_equip`**（公共装扮）——
 * 官方在节日给所有人套上的那套主题（配色/挂件/背景）。删掉这个字段，客户端就按
 * 用户自己的装扮渲染，节日主题自然不生效。
 *
 * ## 为什么不是别的
 * 本轮先查过全量 dex：`festival` / `节日` / `is_festival` 全部与主题无关
 * （创作中心、视频路由参数）；`VIP_THEME_TYPE_FOOL_DAY` 只是愚人节**昵称变装**，
 * 不是「整个主题」。漫游X 的口径就是 `common_equip`，本模块与之对齐。
 */
internal object FestivalThemePolicy {

    /** 装钩站点号（本模块 roam 命名空间内互异）。 */
    internal const val SITE = 218

    internal const val SIG = "roam.disable_festival_theme(strip data.common_equip)"

    /** 开关键（美化页「禁用节日主题」）。 */
    internal val KEY = Prefs.K_ROAM_DISABLE_FESTIVAL_THEME

    /** 公共装扮字段（漫游X `disable_comm_skin` 删的就是它）。 */
    internal const val FIELD_COMMON_EQUIP = "common_equip"

    internal fun enabled(): Boolean = Prefs.bool(KEY)

    /**
     * 从空间接口响应的 `data` 对象里删掉 `common_equip`。
     *
     * 纯逻辑，便于单测：调用方负责判断开关与 `data` 是否为空。
     *
     * @return true = 真的删掉了（调用方需要把 JSON 写回）
     */
    internal fun stripCommonEquip(data: JSONObject?): Boolean {
        if (data == null) return false
        if (!data.has(FIELD_COMMON_EQUIP)) return false
        data.remove(FIELD_COMMON_EQUIP)
        return true
    }
}
