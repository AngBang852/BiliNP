package com.bilipnp.app.feature.quality

internal object PlayerQuality921Policy {
    enum class Surface { HALF, FULL, MINI }
    enum class Network { WIFI, MOBILE, UNKNOWN }
    data class Account(val loggedIn: Boolean, val activeVip: Boolean)
    data class Stream(
        val qn: Int, val needsLogin: Boolean, val needsVip: Boolean, val error: Int,
        val preview: Boolean = false, val limited: Boolean = false, val memberGrant: Boolean = false,
    )

    private val supported = setOf(6, 16, 32, 64, 74, 80, 112, 116, 120, 125, 126, 127)

    fun normalizeQn(qn: Int): Int = if (qn == 15) 16 else qn
    private fun qn(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in supported }

    fun target(surface: Surface, network: Network, half: String?, wifi: String?, mobile: String?, mini: String?): Int? {
        val full = qn(when (network) {
            Network.WIFI -> wifi
            Network.MOBILE -> mobile
            Network.UNKNOWN -> null
        })
        val chosen = when (surface) {
            Surface.FULL -> return full
            Surface.HALF -> half
            Surface.MINI -> mini
        }
        return if (chosen?.trim() == DefaultQnPolicy.FOLLOW_FULL) full else qn(chosen)
    }

    private const val WATCH_DEFAULT = "CAN_WATCH_QN_REASON_DEFAULT"
    private const val WATCH_MEMBER = "CAN_WATCH_QN_REASON_BIG_VIP"
    private const val WATCH_TRIAL = "CAN_WATCH_QN_REASON_VIP_QN_TRY_WATCH"

    fun fromHostMetadata(qn: Int, needsLogin: Boolean, needsVip: Boolean, error: Int,
                         watchReason: String?, unrestricted: Boolean, cutscene: Boolean): Stream =
        Stream(normalizeQn(qn), needsLogin, needsVip, error,
            preview = cutscene || watchReason == WATCH_TRIAL,
            limited = !unrestricted || (watchReason != WATCH_DEFAULT && watchReason != WATCH_MEMBER),
            memberGrant = watchReason == WATCH_MEMBER)

    enum class MemberReason {
        UNVERIFIED_CAP, ACCOUNT_INELIGIBLE, NO_MEDIA, NO_METADATA, NO_ELIGIBLE, CAPPED,
        ALREADY_AT_OR_ABOVE, SELECTED,
    }
    data class MemberDecision(val qn: Int, val reason: MemberReason)

    /**
     * 一条流能不能在本机播。
     *
     * 只放开「账号确实有大会员权益」的会员档；登录要求、试看/受限标记、服务端错误码、
     * DASH 是否真的下发，全部照旧生效。
     */
    private fun eligible(stream: Stream, account: Account, available: Set<Int>) =
        stream.qn in available && stream.error == 0 && !stream.preview && !stream.limited &&
            (!stream.needsLogin || account.loggedIn) &&
            (!(stream.needsVip || stream.memberGrant) || (account.loggedIn && account.activeVip))

    /**
     * 自动起播时是否上到会员档。
     *
     * 只对**真实大会员**生效（沿用元数据判定 `needVip` / `canWatchQnReason`），
     * 仍然受宿主给出的可播放上限 [hostCap] 约束，且不碰试看/受限条目。
     */
    fun preferMember(original: Int, available: Collection<Int>, streams: Collection<Stream>?,
                     account: Account, hostCap: Int? = Int.MAX_VALUE): MemberDecision {
        fun unchanged(reason: MemberReason) = MemberDecision(original, reason)
        val cap = hostCap?.takeIf { it > 0 }?.let(::normalizeQn)
            ?: return unchanged(MemberReason.UNVERIFIED_CAP)
        if (!account.loggedIn) return unchanged(MemberReason.ACCOUNT_INELIGIBLE)
        if (!account.activeVip) return unchanged(MemberReason.ACCOUNT_INELIGIBLE)
        val parsed = available.map(::normalizeQn).filter { it in supported }.toSet()
        if (parsed.isEmpty()) return unchanged(MemberReason.NO_MEDIA)
        if (streams.isNullOrEmpty()) return unchanged(MemberReason.NO_METADATA)
        val qualified = streams.filter {
            (it.needsVip || it.memberGrant) && eligible(it, account, parsed)
        }
        if (qualified.isEmpty()) return unchanged(MemberReason.NO_ELIGIBLE)
        val withinCap = qualified.filter { it.qn <= cap }
        if (withinCap.isEmpty()) return unchanged(MemberReason.CAPPED)
        val best = withinCap.maxOf { it.qn }
        if (best <= normalizeQn(original)) return unchanged(MemberReason.ALREADY_AT_OR_ABOVE)
        return MemberDecision(best, MemberReason.SELECTED)
    }

    /** Never add candidates, change entitlement, or turn a preview into a permanent stream. */
    fun select(
        original: Int, available: Collection<Int>, streams: Collection<Stream>?, account: Account,
        target: Int?, preferVip: Boolean, explicit: Boolean,
    ): Int {
        if (explicit || (target == null && !preferVip)) return original
        val origin = normalizeQn(original)
        val parsed = available.map(::normalizeQn).filter { it in supported }.toSet()
        // Without trustworthy metadata we do not speculate about login, trial or subscription restrictions.
        if (streams == null) return original
        val playable = streams.filter { eligible(it, account, parsed) }
        if (target != null) return playable.asSequence().map { it.qn }.filter { it <= target }.maxOrNull() ?: original
        if (!account.loggedIn || !account.activeVip) return original
        return playable.asSequence().filter { (it.needsVip || it.memberGrant) && it.qn > origin }
            .maxOfOrNull { it.qn } ?: original
    }
}
