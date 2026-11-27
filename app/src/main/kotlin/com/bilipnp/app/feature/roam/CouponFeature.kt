package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger

/**
 * 「自动领取卡券及经验」（批次25，site 115）。
 *
 * 这一项**没有宿主方法可钩**：上游是靠 `ApplicationDelegate` 在宿主启动 2s 后调
 * `CouponAutoReceiver.check()`，整条链路是四个 `api.bilibili.com` 的 HTTP 调用。
 * 所以本模块照同样时序，在宿主进程装载完成后再自己发一遍（见 [CouponPolicy] 的差异说明）。
 *
 * 纪律：
 * - 只在本进程跑一次（`scheduled` 闸）；
 * - 没有 access_key 就直接登记 MISSED 并返回，绝不发无身份请求；
 * - 网络在 daemon 线程，Toast 回主线程；任何异常都吞掉只记日志（不能影响宿主启动）。
 */
internal object CouponFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "coupon"

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var scheduled = false

    @Volatile
    private var note: String = ""

    fun enabled(): Boolean = RoamFeature.enabled() && CouponPolicy.isOn()

    fun schedule(appContext: Context?) {
        val ctx = appContext ?: run {
            note = "no app context"
            return
        }
        if (scheduled) return
        scheduled = true
        val hasKey = CouponPolicy.accessKey().isNotEmpty()
        val armed = enabled() && hasKey
        val reason = when {
            !RoamFeature.enabled() -> GATE_OFF
            !CouponPolicy.isOn() -> "开关关闭，未发起"
            !hasKey -> "缺少 access_key（先在「解锁番剧限制」里复制一次），未发起"
            else -> "宿主启动 ${CouponPolicy.START_DELAY_MS}ms 后自建调用链"
        }
        val ok = HookRegistry.register(F, CouponPolicy.SITE, CouponPolicy.SIG, resolved = true, armed = armed, reason = reason)
        Logger.i("roam", "auto_coupon batch25: 115=${stateOf(ok, armed)}  [site115 self http vip/privilege + share/finish] key=${if (hasKey) "yes" else "no"}")
        if (!armed) return
        main.postDelayed({ runCatching { runOnce(ctx) } }, CouponPolicy.START_DELAY_MS)
    }

    /** 真跑一遍（阻塞，调用方保证不在主线程；[schedule] 里已放进 postDelayed）。 */
    internal fun runOnce(ctx: Context) {
        val key = CouponPolicy.accessKey()
        if (key.isEmpty()) return
        val infoUrl = CouponPolicy.withAccessKey(CouponPolicy.INFO_URL, key) ?: return
        val info = HttpText.getText(infoUrl, headers = HEADERS)
        if (info == null) {
            Logger.w("roam", "$TAG: 取券列表失败（网络或登录态）")
            return
        }
        var couponCount = 0
        for (type in CouponPolicy.couponTypes(info)) {
            val url = CouponPolicy.withAccessKey(CouponPolicy.RECEIVE_URL, key) ?: break
            val resp = HttpText.postForm(url, CouponPolicy.receiveFields(type), HEADERS)
            if (CouponPolicy.isOk(resp)) couponCount++
            Logger.i("roam", "$TAG: receive type=$type ok=${CouponPolicy.isOk(resp)}")
        }
        var experience = false
        if (CouponPolicy.needExperience(info)) {
            val url = CouponPolicy.withAccessKey(CouponPolicy.EXPERIENCE_URL, key) ?: return
            experience = CouponPolicy.isOk(HttpText.postForm(url, emptyMap(), HEADERS))
            Logger.i("roam", "$TAG: experience ok=$experience")
        }
        val share = receiveShareExperience(ctx, key)
        val text = CouponPolicy.summary(couponCount, experience, share)
        if (text.isNotEmpty()) {
            main.post {
                runCatching {
                    Toast.makeText(ctx, "哔哩NP 已领取：$text", Toast.LENGTH_LONG).show()
                }
            }
        }
        Logger.i("roam", "$TAG: done coupons=$couponCount experience=$experience share=$share")
    }

    /**
     * 分享经验那条需要 appkey 签名：先拼未签名参数，交给宿主 `LibBili#signQuery` 算签名，
     * 再原样把签名后的 query 当请求体发出去（二次编码会破坏签名）。
     */
    private fun receiveShareExperience(ctx: Context, key: String): Boolean {
        val cid = CouponPolicy.pickShareCid(shareSeed())
        val params = CouponPolicy.shareFields(key, cid)
        val signed = AppSigner.sign(ctx.classLoader, params)
        val query = signed.query ?: run {
            Logger.w("roam", "$TAG: 分享经验跳过，签名失败：${signed.reason}")
            return false
        }
        val resp = HttpText.postRawForm(CouponPolicy.SHARE_URL, query, HEADERS)
        val ok = CouponPolicy.shareSucceeded(resp)
        Logger.i("roam", "$TAG: share ok=$ok cid=$cid")
        return ok
    }

    /** cid 只用来让「分享哪条视频」看着不那么死板，用当前时间取模即可。 */
    private fun shareSeed(): Int = ((System.currentTimeMillis() / 60_000L) % COUPON_SHARE_MOD).toInt()

    private fun stateOf(ok: Boolean, armed: Boolean): String = when {
        !ok -> "DUP"
        armed -> "ARMED"
        else -> "MISSED"
    }

    private const val COUPON_SHARE_MOD = 10_000L
    private const val GATE_OFF = "master/roam feature off"
    private val HEADERS = mapOf("Referer" to "https://www.bilibili.com/")
}
