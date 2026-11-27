package com.bilipnp.app.core.config

import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置备份格式（批次6 · E 区「备份和还原 / 导出配置 / 导入配置」）。
 *
 * 本对象是**纯逻辑**：只做 Map ⇄ JSON 的编解码与校验，不碰文件、不碰 SharedPreferences，
 * 因此可以完全用 JVM 单测覆盖（含全部拒绝路径）。
 *
 * 格式（`bilipnp-config.json`）：
 * ```json
 * {
 *   "format": "bilipnp-config",
 *   "schema": 2,
 *   "exportedAt": 1760456789012,
 *   "module": "1.0",
 *   "count": 3,
 *   "values": { "roam.enable_av": true, "sponsor.stats.count": 12 },
 *   "appearance": { "theme.mode": "dark", "accent": 0, "radius": 16, ... }
 * }
 * ```
 *
 * ★ schema 2（2026-10-29 用户：「备份是要备份模块本身的设置和功能页的设置」）：
 *   - `values`    = **功能页配置**（[Prefs]，宿主侧 SharedPreferences，键形如 `roam.*`）
 *   - `appearance`= **模块界面设置**（[com.bilipnp.app.ui.nativeui.UiPrefs]，
 *     独立 SP 文件 `bilipnp_ui`，键形如 `theme.mode` / `radius` / `background`）
 *   两者是**两套不同的存储**，所以分区存放而不是混在一个 map 里（键前缀不冲突但语义不同）。
 *   schema 1 的旧备份没有 `appearance` 字段，导入时按「无外观设置」处理 —— 向后兼容。
 *
 * ★ 设计取舍：**只备份"已修改项"**，不备份默认值表（理由见 [Prefs.snapshot]）。
 * ★ 类型：只支持 Boolean / String / Int / Long 四类标量 —— 与 [Prefs.write] 的支持面
 *   严格一致。上游用 StringSet 存的键（`hided_drawer_items` 等）在本模块一律是
 *   **换行分隔的字符串**，所以备份格式里**不存在数组**；解析时遇到数组一律跳过并留证，
 *   而不是猜一个分隔符去还原（猜错就是静默数据损坏）。
 */
internal object ConfigBackup {

    /** 格式标识：解析时首查此字段，防止把任意 JSON 当配置导入。 */
    const val FORMAT = "bilipnp-config"

    /** 当前 schema 版本。**只增不改语义**：加字段 = 升版本，旧版本读到更高版本要拒绝。 */
    const val SCHEMA = 2

    /** 导出结果：JSON 文本 + 实际写入条数 + 因类型不支持被跳过的键。 */
    data class Dump(
        val json: String,
        val count: Int,
        val skipped: List<String>,
        /** 外观设置的条数（schema 2 起）。 */
        val appearanceCount: Int = 0,
    )

    /** 解析结果：`error != null` 表示整份文件不可用（[ok] 为 false）。 */
    data class Parsed(
        val schema: Int,
        val values: Map<String, Any>,
        val skipped: List<String>,
        val error: String?,
        /** 外观设置（schema 2 起；schema 1 为空）。值已按 [decode] 归一，未做白名单校验。 */
        val appearance: Map<String, Any> = emptyMap(),
    ) {
        val ok: Boolean get() = error == null
    }

    // ------------------------------------------------------------------ 导出

    /**
     * 序列化。键按字典序输出 —— 备份文件要能被 `diff`（用户之间对比配置时很有用）。
     *
     * @param values [Prefs.snapshot] 的结果（真实存储类型）
     * @param appearance [com.bilipnp.app.ui.nativeui.UiPrefs] 的 `toMap()`
     *        （schema 2 起；空 map = 不写该段）
     */
    fun export(
        values: Map<String, Any?>,
        exportedAt: Long,
        moduleVersion: String,
        appearance: Map<String, Any> = emptyMap(),
    ): Dump {
        val body = JSONObject()
        val skipped = ArrayList<String>()
        var count = 0
        for (k in values.keys.sorted()) {
            val enc = encode(values[k])
            if (enc == null) {
                skipped += k
                continue
            }
            body.put(k, enc)
            count++
        }
        // 外观设置：UiPrefs 的键都是受控常量（theme.mode / radius / …），
        // 与 Prefs 的键空间不冲突，原样写进独立分区。
        val appearanceBody = JSONObject()
        var appearanceCount = 0
        for (k in appearance.keys.sorted()) {
            val enc = encode(appearance[k])
            if (enc == null) {
                skipped += "appearance:$k"
                continue
            }
            appearanceBody.put(k, enc)
            appearanceCount++
        }

        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("schema", SCHEMA)
        root.put("exportedAt", exportedAt)
        root.put("module", moduleVersion)
        root.put("count", count)
        root.put("values", body)
        if (appearanceCount > 0) {
            root.put("appearanceCount", appearanceCount)
            root.put("appearance", appearanceBody)
        }
        return Dump(root.toString(2), count, skipped, appearanceCount)
    }

    /** 单值编码：只放行四类标量，其余（含 Set/List/自定义对象）返回 null 表示跳过。 */
    fun encode(value: Any?): Any? = when (value) {
        is Boolean, is String, is Int, is Long -> value
        else -> null
    }

    // ------------------------------------------------------------------ 导入

    /**
     * 解析并**逐键校验**。任何一键不合法只跳过该键，不让整份备份失败；
     * 只有"这根本不是本模块的备份"才整体拒绝。
     */
    fun parse(json: String): Parsed {
        val root = runCatching { JSONObject(json) }.getOrElse {
            return Parsed(0, emptyMap(), emptyList(), "不是合法 JSON（${it.javaClass.simpleName}）")
        }

        val format = root.optString("format", "")
        if (format != FORMAT) {
            return Parsed(0, emptyMap(), emptyList(), "格式标识不匹配：期望 $FORMAT，实际 \"$format\"")
        }
        val schema = root.optInt("schema", -1)
        if (schema <= 0) {
            return Parsed(0, emptyMap(), emptyList(), "缺少 schema 字段")
        }
        if (schema > SCHEMA) {
            return Parsed(
                schema, emptyMap(), emptyList(),
                "备份来自更新版本（schema=$schema > $SCHEMA），请先升级模块再导入",
            )
        }

        val obj = root.optJSONObject("values")
            ?: return Parsed(schema, emptyMap(), emptyList(), "缺少 values 对象")

        val values = LinkedHashMap<String, Any>()
        val skipped = ArrayList<String>()
        for (k in obj.keys().asSequence().sorted()) {
            if (!Prefs.isAllowedKey(k)) {
                skipped += k
                continue
            }
            val v = Prefs.coerce(k, decode(obj.opt(k)))
            if (v == null || !Prefs.withinDomain(v)) {
                skipped += k
                continue
            }
            values[k] = v
        }

        // 外观设置（schema 2 起）：键空间独立（`theme.mode` / `radius` / …），
        // 不走 Prefs 白名单；类型归一后原样交给调用方，由 UiPrefs 自己消费。
        val appearance = LinkedHashMap<String, Any>()
        root.optJSONObject("appearance")?.let { a ->
            for (k in a.keys().asSequence().sorted()) {
                val v = decode(a.opt(k)) ?: run { skipped += "appearance:$k"; null } ?: continue
                appearance[k] = v
            }
        }
        return Parsed(schema, values, skipped, null, appearance)
    }

    /**
     * 单值解码：JSON 数字统一收敛成 Int/Long（org.json 对整数可能给 Int/Long/Double）。
     * 非整数的浮点数返回 null —— 本模块没有浮点配置项，接受它只会制造意外类型。
     */
    fun decode(raw: Any?): Any? = when (raw) {
        null -> null
        is Boolean, is String, is Int, is Long -> raw
        is Number -> {
            val d = raw.toDouble()
            if (d.isNaN() || d.isInfinite() || d % 1.0 != 0.0) {
                null
            } else if (d >= Int.MIN_VALUE.toDouble() && d <= Int.MAX_VALUE.toDouble()) {
                d.toInt()
            } else if (d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) {
                d.toLong()
            } else {
                null
            }
        }
        is JSONArray, is JSONObject -> null
        else -> null
    }

    /** 人类可读的摘要（菜单副标题/Toast 用）。 */
    fun describe(dump: Dump): String {
        // ★ 注意 `${dump.count}` 必须带花括号：`"$dump.count"` 会被解析成
        //   `dump.toString() + ".count"`，输出 data class 的 toString —— 单测抓过这个 bug。
        val base = "已导出 ${dump.count} 项"
        return if (dump.skipped.isEmpty()) base else "$base，跳过 ${dump.skipped.size} 项（类型不支持）"
    }
}
