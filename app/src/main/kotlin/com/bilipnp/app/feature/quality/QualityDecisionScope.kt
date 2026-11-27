package com.bilipnp.app.feature.quality

/**
 * 画质放行决策 —— 纯逻辑，无 Android 依赖。
 *
 * 语义对齐上游 bili-hook `QualityDecisionScope.java:29-31` 的
 * `shouldGrant(boolean loggedIn, int ceiling)`：**登录** 且 **用户所选档位本身是会员档**
 * 才允许让决策点考虑会员画质条目。
 *
 * 三条不变量（技术方案 §1.3 INV-3 / INV-4）：
 * 1. 不满足条件时绝不放行 —— 宁可画质低一档，也不能伪造会员状态；
 * 2. 决策函数**不存储**任何 qn、**不触碰**请求构造、只在被调用的那一帧生效；
 * 3. 服务端没有返回所选档位时保持实际画质（[Decision.keepActual]），
 *    不允许把"没拿到"偷换成"给了更高档"。
 */
object QualityDecisionScope {

    /**
     * 是否允许在本次画质决策中考虑会员档位。
     *
     * @param loggedIn 宿主当前是否已登录（真实值，不做任何推断）
     * @param ceilingIsPremium 用户所选的目标档位本身是否为会员档
     *   （非会员选了 1080P 这种免费高档，不属于"会员档"，走宿主原生策略即可）
     */
    fun shouldGrant(loggedIn: Boolean, ceilingIsPremium: Boolean): Boolean =
        loggedIn && ceilingIsPremium

    /**
     * 一次决策的结论。
     *
     * @param granted 本次决策点允许考虑会员档位
     * @param reason 可解释的原因 —— 诊断与验收都靠它，不接受"反正没生效"
     */
    data class Decision(val granted: Boolean, val reason: String)

    /**
     * 完整决策入口：把"选了什么"和"服务端给了什么"收敛成一个结论。
     *
     * @param loggedIn 真实登录态
     * @param selectedQn 用户所选档位（宿主 SP 里的偏好值）
     * @param selectedIsPremium 所选档位是否为会员档
     * @param serverOfferedQn 服务端本次实际返回的档位；null 表示未返回所选档位
     * @param serverOfferedIsPremium 服务端返回档位是否为会员档
     */
    fun decide(
        loggedIn: Boolean,
        selectedQn: Int,
        selectedIsPremium: Boolean,
        serverOfferedQn: Int?,
        serverOfferedIsPremium: Boolean,
    ): Decision {
        // 没选或者选的是免费档：完全交给宿主原生策略，模块不介入。
        if (selectedQn <= 0 || !selectedIsPremium) {
            return Decision(false, "no premium selection")
        }
        if (!shouldGrant(loggedIn, selectedIsPremium)) {
            return Decision(false, if (loggedIn) "selected ceiling not premium" else "not logged in")
        }
        // 服务端没给所选档位：保持实际画质，绝不向上回退（INV-4）。
        if (serverOfferedQn == null) {
            return Decision(false, "server did not return selection; keep actual")
        }
        if (!serverOfferedIsPremium) {
            return Decision(false, "server returned non-premium quality; keep actual")
        }
        return Decision(true, "grant within decision window")
    }
}

/**
 * 窗口化 VIP 伪造（INV-3）。
 *
 * 只有在 [begin] 与 [end] 之间的**同一调用帧**里，[isForgedVip] 才为 true；
 * 离开窗口立即回到真实值。宿主里所有 VIP 门控 UI 都读同一个谓词，
 * 全局伪造等于把付费墙整体拆掉 —— 这是本模块的红线。
 */
object VipWindow {

    private val FRAME = ThreadLocal.withInitial { 0 }

    /** 进入决策帧；返回帧令牌，交给 [end] 做配对（防御重复 begin/end）。 */
    fun begin(): Int {
        FRAME.set(FRAME.get() + 1)
        return FRAME.get()
    }

    /** 离开决策帧；只接受 [begin] 返回的最新令牌。 */
    fun end(token: Int) {
        if (FRAME.get() == token) {
            FRAME.set(token - 1)
        }
    }

    /** 当前线程是否处于放行帧内。 */
    fun isActive(): Boolean = FRAME.get() > 0

    /**
     * 在放行帧内执行 [block]，返回其结果；帧结束后谓词自动回落。
     * 嵌套调用是安全的（计数式），异常也会正确退出帧。
     */
    inline fun <T> withFrame(block: () -> T): T {
        val token = begin()
        try {
            return block()
        } finally {
            end(token)
        }
    }
}
