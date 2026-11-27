package com.bilipnp.app.feature.roam

/**
 * 清单行 235「强制旧版直播间样式」的纯逻辑（site 51）。
 *
 * ## 上游口径（逐字可复刻的一项）
 *
 * 上游 `C0308o0.java:113-127` 的判据就是「入参 String == `live_new_room_setting`」，
 * 命中后把结果 JSON 里的 `all_new_room_enable` 从 `"2"` 改成 `"0"`。
 * 7.4.0 里同形状同语义的泛型 KV getter 是
 * `Lcom/bilibili/bililive/tec/kvfactory/a;->y(Ljava/lang/String;)Ljava/lang/String;`
 * （file_id=16 = classes17.dex 有实体，18 opcodes，public；file_id=15 是接口声明）
 * —— 不需要行为等价推导，是本批 7 项里唯一能**逐字**对齐上游的一项。
 *
 * 字符串池实测（dexsql dataset-2，2026-10-15）：
 * `live_new_room_setting` 在 `kvfactory/a;->{g0,i0,s}`（file 16）与
 * `kvfactory/room/a;->supportKeys` 里都有，`all_new_room_enable` 也有命中。
 *
 * ## 为什么自己写 JSON 改写
 *
 * 这是**纯函数**，要能在桌面 JVM 单测里跑：`org.json` 在 Android 上有、在 JVM 单测里
 * 是抛异常的桩，所以这里只做**token 级**的最小改写（找键 → 找冒号 → 换值），
 * 不改动其余任何字节、不重新序列化、不碰转义 —— 宁可少改也不要改坏宿主数据。
 */
object LiveRoomLegacyPolicy {

    const val SITE = 51

    const val HOST_CLASS = "com.bilibili.bililive.tec.kvfactory.a"
    const val METHOD_GET_STRING = "y"

    /** 触发键：只有这一个键的结果会被改写。 */
    const val KEY_LIVE_NEW_ROOM = "live_new_room_setting"

    /** 目标 JSON 键。 */
    const val JSON_KEY = "all_new_room_enable"

    /** 旧版样式 = `"0"`。 */
    const val LEGACY_VALUE = "0"

    const val SIG = "roam.revert_live_room_feed(kvfactory.a.y)"

    const val TITLE = "强制旧版直播间样式"

    const val SUMMARY = "把直播间 KV 里的 all_new_room_enable 改成 0（只改这一个键的结果）"

    /** 是不是我们要处理的键（上游判据逐字复刻）。 */
    fun shouldHandle(key: String?): Boolean = key == KEY_LIVE_NEW_ROOM

    /**
     * 把 `json` 里 [JSON_KEY] 的值改成 [LEGACY_VALUE]。
     *
     * - 返回 `null` 表示"不需要改"（键不存在 / 值已经是 0 / 结构不像 JSON / **值不是数字字面量**）——
     *   调用方据此原样返回宿主结果。
     * - 值可以是字符串（`"2"`）或裸数字（`2`）两种形态，两种都能改。
     * - **只改数字字面量**（对抗审查 E3）：原值是 `true`/`false`/`null` 时替换成裸 `0` 会类型突变，
     *   原值是对象/数组时按「找下一个 `,`」扫描会在第一个逗号处截断、产出**语法损坏的 JSON**
     *   （宿主解析失败会导致整份直播配置读不到）。非数字一律原样返回（fail-soft）。
     */
    fun rewrite(json: String?): String? {
        if (json.isNullOrEmpty()) return null
        val keyToken = "\"$JSON_KEY\""
        val keyAt = json.indexOf(keyToken)
        if (keyAt < 0) return null
        var i = keyAt + keyToken.length
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != ':') return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length) return null

        val valueStart: Int
        val valueEnd: Int
        when (json[i]) {
            '"' -> {
                valueStart = i + 1
                val close = json.indexOf('"', valueStart)
                if (close < 0) return null
                valueEnd = close
            }
            '{', '[' -> {
                // 对象/数组：括号配平找真正的结束位置，不用「找下一个 , / }」。
                valueStart = i
                valueEnd = balancedEnd(json, i) ?: return null
            }
            else -> {
                valueStart = i
                var j = i
                while (j < json.length && json[j] != ',' && json[j] != '}' && json[j] != ']' && !json[j].isWhitespace()) j++
                valueEnd = j
                // 无引号且一个字符都没有（`{"k":}` / `{"k": }` / `{"k":,`）⇒ 这不是一个值，
                // 不猜、不补，直接原样返回（单测 `missing key or non json input needs no change` 抓到）。
                if (valueEnd == valueStart) return null
            }
        }

        val current = json.substring(valueStart, valueEnd)
        if (!isNumericLiteral(current)) return null
        if (current == LEGACY_VALUE) return null
        // 引号形态下 valueStart 已经越过开引号，闭引号**不跳过**：只替换值本体，
        // 引号、空白、逗号、后续键全部原样保留。
        return json.substring(0, valueStart) + LEGACY_VALUE + json.substring(valueEnd)
    }

    /**
     * 从 `start` 处的 `{`/`[` 出发做括号配平，返回匹配的闭括号下标；结构不完整返回 null。
     * 字符串字面量里的括号不计数，`\` 转义会跳过下一个字符。
     */
    private fun balancedEnd(json: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var i = start
        while (i < json.length) {
            val c = json[i]
            if (inString) {
                when (c) {
                    '\\' -> i++
                    '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return null
    }

    /** 纯数字字面量判定（可选负号、可选小数部分，至少要有一位数字）。 */
    internal fun isNumericLiteral(raw: String): Boolean {
        if (raw.isEmpty()) return false
        var i = if (raw[0] == '-') 1 else 0
        if (i >= raw.length) return false
        var digits = 0
        var dot = false
        while (i < raw.length) {
            val c = raw[i]
            when {
                c.isDigit() -> digits++
                c == '.' && !dot -> dot = true
                else -> return false
            }
            i++
        }
        return digits > 0
    }

    /** 设置页摘要用的一行话。 */
    fun describe(enabled: Boolean): String =
        if (enabled) "已开启：命中 $KEY_LIVE_NEW_ROOM 时把 $JSON_KEY 改成 $LEGACY_VALUE" else "已关闭：直播间 KV 原样返回"
}
