package com.bilipnp.app.feature.sponsor

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 私有 ID 生成器 + **公开 ID 派生**（上游 BiliSponsorSkip `Identity.kt` 语义移植，
 * 公开 ID 部分对齐 SponsorBlock 官方规范）。
 *
 * 私有 ID（本模块身份的唯一凭据）：
 * - 字符集 = 大小写字母 + 数字（62 字符）；
 * - 默认长度 36；有效性判定 = 去空白后长度 ≥ 32；
 * - 只在用户显式开启「提交片段」后才随请求出站（技术方案 §5.2）；
 * - **只在设置页显示掩码**（[mask]），完整值不落任何展示面。
 *
 * 公开 ID（可公开的、由私有 ID 单向派生的标识）：
 * - 规范（`技术方案.md:412`）：把私有 ID 连续做 [HASH_ROUNDS] 次 SHA-256，每轮的输入是
 *   **上一轮的小写十六进制串**，最终取十六进制，长度固定 64；
 * - 性质：单向 —— 拿到公开 ID 无法反推私有 ID；
 * - 用途：贡献页/排行对外的稳定标识；提交载荷里**始终用私有 ID**，绝不用公开 ID。
 */
object SponsorIdentity {

    internal const val CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    internal const val DEFAULT_LENGTH = 36
    internal const val MIN_VALID_LENGTH = 32

    /** SponsorBlock 规范：公开 ID = SHA-256 迭代 5000 次。写死，不做配置。 */
    internal const val HASH_ROUNDS = 5000

    /** 掩码两侧各保留的字符数。 */
    internal const val MASK_KEEP = 4

    private val random = SecureRandom()

    fun generate(length: Int = DEFAULT_LENGTH): String = buildString(length) {
        repeat(length) { append(CHARACTERS[random.nextInt(CHARACTERS.length)]) }
    }

    fun isValid(value: String?): Boolean = !value.isNullOrBlank() && value.trim().length >= MIN_VALID_LENGTH

    /**
     * 展示用掩码：`ABCD…WXYZ`（长度不足 2×[MASK_KEEP] 时全掩）。
     *
     * 与「只显掩码」的红线一致 —— 设置页任何位置都不打印完整私有 ID。
     */
    fun mask(value: String?): String {
        val v = value?.trim().orEmpty()
        if (v.isEmpty()) return ""
        if (v.length <= MASK_KEEP * 2) return "…"
        return v.substring(0, MASK_KEEP) + "…" + v.substring(v.length - MASK_KEEP)
    }

    /** 掩码 + 长度，供菜单摘要一行显示；空值返回空串（调用方自己决定文案）。 */
    fun describe(value: String?): String {
        val v = value?.trim().orEmpty()
        if (v.isEmpty()) return ""
        return "${mask(v)}（${v.length} 位）"
    }

    /**
     * 公开 ID 派生（`技术方案.md:412`：「公开 ID = SHA256(私人 ID) 迭代 5000 次，64 字符」）。
     *
     * ★ 迭代的输入是**上一轮摘要的小写十六进制串**（不是原始摘要字节）—— 这是
     * SponsorBlock 参考实现 `getHash()`（`hash = sha256hex(hash)` 循环 5000 次）的写法，
     * 换一种迭代口径会得到完全不同的 64 位串，与生态对不上。
     * 金标准自测向量（用 .NET SHA256 独立算过，见 `SponsorIdentityTest`）：
     * `"ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"` → `4006b0d3d8e6fd1aba5ada96cbbd035c225e4c982b8ca9e56fcbe315908eeeba`。
     *
     * 空/非法输入返回空串 —— 调用方据此显示「未配置」。
     * 公开 ID **只用于展示**，任何提交载荷里都不出现（提交一律带私有 ID）。
     */
    fun publicId(privateId: String?): String {
        val seed = privateId?.trim().orEmpty()
        if (seed.isEmpty()) return ""
        // 5000 轮 SHA-256 在 ART 上约百毫秒量级（对抗审查 F4 实测桌面 19ms/次），
        // 设置页会重复问同一个 seed（摘要 + 对话框），所以按 seed 记住上一次结果。
        val hit = cachedSeed
        if (hit != null && hit == seed) {
            val cached = cachedPublic
            if (cached.isNotEmpty()) return cached
        }
        val derived = derive(seed)
        cachedSeed = seed
        cachedPublic = derived
        return derived
    }

    /** 派生本体（无缓存），供单测与 [publicId] 调用。 */
    internal fun derive(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var hex = hex(digest.digest(seed.toByteArray(Charsets.UTF_8)))
        repeat(HASH_ROUNDS - 1) {
            hex = hex(digest.digest(hex.toByteArray(Charsets.UTF_8)))
        }
        return hex
    }

    @Volatile
    private var cachedSeed: String? = null

    @Volatile
    private var cachedPublic: String = ""

    /** 公开 ID 的前 16 位（菜单一行展示用）；空输入返回空串。 */
    fun publicIdShort(privateId: String?): String = publicId(privateId).take(16)

    /**
     * **缓存优先**的公开 ID 短值（2026-11-01 用户：「公开 ID（派生）也是直接显示出来就行不要弹窗」）。
     *
     * 关键约束：5000 轮 SHA-256 在真机上约百毫秒 —— 菜单是**主线程逐行构建**的，
     * 直接调 [publicIdShort] 会把整页拖住（对抗审查 F4 就是这条）。
     *
     * ⇒ 两条路径：
     * 1. [cachedSeed] 命中所请求的 seed ⇒ 立刻返回（绝大多数情况，因为进页面时预热过）；
     * 2. 没命中 ⇒ **返回空串**，调用方显示「计算中…」，并在后台线程调 [warmPublicId]
     *    算完再让页面刷新。
     */
    fun publicIdShortCached(privateId: String?): String {
        val seed = privateId?.trim().orEmpty()
        if (seed.isEmpty()) return ""
        val hit = cachedSeed
        if (hit != null && hit == seed && cachedPublic.isNotEmpty()) return cachedPublic.take(16)
        return ""
    }

    /**
     * 后台预热公开 ID（算完调 [onDone]）。
     *
     * 已缓存时**不**起线程、直接回调 —— 避免每次进页面都白起一个线程。
     */
    fun warmPublicId(privateId: String?, onDone: () -> Unit) {
        val seed = privateId?.trim().orEmpty()
        if (seed.isEmpty()) return
        val hit = cachedSeed
        if (hit != null && hit == seed && cachedPublic.isNotEmpty()) return
        Thread({
            runCatching { publicId(seed) }
            onDone()
        }, "bilipnp-sponsor-pubid").apply { isDaemon = true }.start()
    }

    internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0xF])
        }
    }
}
