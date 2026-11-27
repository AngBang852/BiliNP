package com.bilipnp.app.core.util

/**
 * aid ⇄ bvid 纯本地换算。
 *
 * 7.4.0 的播放链路请求 `com.bapis.bilibili.app.playurl.v1.PlayViewReq` 上**只有 aid 没有 bvid**
 * （实例字段为 `aid_ : J` / `cid_ : J`，无 `bvid_`、无 `getBvid()`），
 * 而空降助手的数据源 `GET /api/skipSegments/{sha256(BVID)[0..3]}` 必须用 BVID。
 * 因此换算必须在模块内离线完成。
 *
 * 该换算是纯函数：不读账号凭据、不发网络请求、不写磁盘 —— 符合 INV-2 与 INV-5。
 * 详见 `评审-锚点审计-7.4.0签名级.md` §2、§5。
 *
 * ## ★★ 2026-11-03 重写：旧算法对**新版 BV 号**全部算错
 *
 * 老实现用的是 2018 年的算法（`XOR 177451812 / +8728348608`，6 个 base-58 位、
 * 固定模板 `BV1__4_1_7__`）。这套只对**早期小 aid** 成立。
 *
 * 真机实测暴露：首页卡片算出来的 bvid 形如 `BV1Nx4P1r7HX`，
 * 拿去做 `GET /api/videoLabels/…` 永远查不到，`https://api.bilibili.com/x/web-interface/view`
 * 直接返回 **-404** ⇒ 封面标签在首页/热门/关注全都不显示
 * （用户：「除了用户空间页其他还没看到标记」）。
 *
 * B 站现行的编号是 **51 位 aid + 11 位 base-58**（`BV1` + 9 位），
 * 字母表与位序都换过。本实现按现行算法：
 *
 * - `tmp = (MAX_AID or aid) xor 23442827791579`，从**最低位**开始填 `b[11] → b[9]`；
 * - 填完交换 `b[3]↔b[9]`、`b[4]↔b[7]`；
 * - 字母表 base-58 顺序为 [ALPHABET]。
 *
 * **字母表来源**：不是抄的 —— 用 B 站热门榜 150 条真实 `(aid, bvid)` 反推出来的，
 * 150/150 全部自洽，且能同时算出老号 `aid=2 → BV1xx411c7mD` 和新号
 * `aid=117190112320232 → BV1uXtb6iEwJ`。推导脚本见 `tools/bv_derive2.py`。
 */
object BvConverter {

    /** base-58 字母表（下标 = 数值）。由 150 条真实 (aid,bvid) 反推得出。 */
    private const val ALPHABET = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"

    private const val BASE = 58L

    /** 现行 BV 号对应的魔数（与 [MAX_AID] 一起把 aid 抬到 51 位空间）。 */
    private const val XOR_CODE = 23442827791579L

    /** aid 有效位掩码（51 位）。 */
    private const val MASK_CODE = (1L shl 51) - 1

    /** 填充用的高位标记，保证结果固定 11 位 base-58。 */
    private const val MAX_AID = 1L shl 51

    /** bvid 长度（`BV1` + 9 位）。 */
    private const val BVID_LEN = 12

    /** 反查表：字符 → 数值，-1 表示非法。 */
    private val REV = IntArray(128) { -1 }.also { rev ->
        ALPHABET.forEachIndexed { i, c -> rev[c.code] = i }
    }

    /**
     * aid → bvid。
     *
     * @return 12 位 bvid；aid 非法（<= 0）时返回 null。
     */
    fun toBvid(aid: Long): String? {
        if (aid <= 0L) return null
        val b = "BV1000000000".toCharArray()
        var tmp = (MAX_AID or aid) xor XOR_CODE
        var idx = b.size - 1
        while (tmp > 0L && idx >= 0) {
            b[idx] = ALPHABET[(tmp % BASE).toInt()]
            tmp /= BASE
            idx--
        }
        // 现行算法最后两步交换
        val t1 = b[3]; b[3] = b[9]; b[9] = t1
        val t2 = b[4]; b[4] = b[7]; b[7] = t2
        return String(b)
    }

    /**
     * bvid → aid。
     *
     * @return aid；bvid 长度/前缀/字符非法时返回 null。
     */
    fun toAid(bvid: String?): Long? {
        if (bvid == null || bvid.length != BVID_LEN) return null
        if (!bvid.startsWith("BV1")) return null
        // 先反交换
        val b = bvid.toCharArray()
        val t1 = b[3]; b[3] = b[9]; b[9] = t1
        val t2 = b[4]; b[4] = b[7]; b[7] = t2
        var tmp = 0L
        for (i in 3 until b.size) {
            val c = b[i]
            val v = if (c.code < 128) REV[c.code] else -1
            if (v < 0) return null
            tmp = tmp * BASE + v
        }
        val aid = (tmp and MASK_CODE) xor XOR_CODE
        return if (aid > 0L) aid else null
    }

    /** 宽松校验：只判断形态是否像 bvid，不判断 aid 是否有效。 */
    fun looksLikeBvid(s: String?): Boolean {
        if (s == null || s.length != BVID_LEN || !s.startsWith("BV1")) return false
        for (i in 3 until s.length) {
            val c = s[i]
            if (c.code >= 128 || REV[c.code] < 0) return false
        }
        return true
    }
}
