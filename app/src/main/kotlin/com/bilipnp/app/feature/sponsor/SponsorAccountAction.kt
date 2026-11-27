package com.bilipnp.app.feature.sponsor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「空降助手」账号面的三个动作：设置私有 ID、设置公开用户名、看统计与贡献数据。
 *
 * 这一块补的是清单里的四个 ⚠️（引擎早就在，**只缺宿主内设置面**）：
 * ① 私有用户 ID 无 UI（此前只能走推送通道写值）；
 * ② 公开用户名无 UI，且公开 ID 派生未实现；
 * ③ 本地统计只记总量、未按分类分列；
 * ④ 贡献数据（getViewsForUser/getSavedTimeForUser）拉了没地方显示。
 *
 * 行为红线（与全模块一致）：
 * - 私有 ID 在**任何摘要/日志/QSS 里都只出现掩码**（[SponsorIdentity.mask]）；只有用户
 *   主动点进输入框时才把完整值填进 `EditText`（那是用户自己的设备、自己的凭据）。
 * - 公开 ID 是**派生值**，不落盘、不出站，任何提交载荷里都只用私有 ID。
 * - 联网动作（setUsername / 贡献数据）一律先过 `sponsor.net` 与私有 ID 两道门。
 */
internal object SponsorAccountAction {

    // ---- 文案 ------------------------------------------------------------------

    const val TITLE_PRIVATE_ID = "私有用户 ID"
    const val TITLE_USERNAME = "公开用户名"
    const val TITLE_PUBLIC_ID = "公开 ID（派生）"
    const val TITLE_STATS = "本地统计"
    const val TITLE_CONTRIBUTION = "贡献数据"
    const val TITLE_USER_INFO = "用户资料"

    const val HINT_USERNAME = "3–30 字符；留空 = 清除"

    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLOSE = "关闭"
    const val BUTTON_CANCEL = "取消"

    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_DIALOG_FAILED = "打开对话框失败，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"

    const val MSG_ID_TOO_SHORT = "私有 ID 太短：至少 32 位"
    const val MSG_USERNAME_BAD = "用户名不合规：3–30 字符，不能含空格或控制字符"
    /** 门控文案引用 [SponsorFeature] 的单一来源，两处不再各写一份。 */
    const val MSG_NET_OFF = SponsorFeature.MSG_NET_OFF
    const val MSG_NO_ID = SponsorFeature.MSG_NO_ID
    const val MSG_BUSY = SponsorFeature.MSG_BUSY
    const val MSG_FETCHING = "正在提交…"
    const val MSG_FETCHING_CONTRIBUTION = "正在拉取贡献数据…"

    const val SUMMARY_UNSET = "未配置"
    const val SUMMARY_NO_CACHE = "尚未拉取"
    const val SUMMARY_PUBLIC_ID_COMPUTING = "计算中…"

    /**
     * 私有 ID 的**只读**摘要（2026-11-01 用户：「私有用户 ID 应该是不能改的吧」）。
     *
     * 为什么不做成可编辑：它是服务端身份凭据 —— 改了等于换账号，
     * 之前提交的片段、声誉、贡献统计全留在旧 ID 上，用户看不出任何提示。
     * 所以页面上只展示掩码 + 长度，改不了。
     */
    fun privateIdReadOnlySummary(): String =
        SponsorIdentity.describe(Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID)).ifEmpty { SUMMARY_UNSET }

    const val USERNAME_MIN = 3
    const val USERNAME_MAX = 30

    // ---- 纯校验（单测覆盖） ------------------------------------------------------

    /**
     * 校验收到的私有 ID：`null` = 可以保存；否则返回用户可读原因。
     * 空串合法 = **清除**（不是错误），理由：用户要能退回「未配置」状态。
     */
    fun idProblem(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        return if (v.length >= SponsorIdentity.MIN_VALID_LENGTH) null else MSG_ID_TOO_SHORT
    }

    /**
     * 校验公开用户名：空串合法 = 清除；否则 3–30 字符、不含空白与控制字符。
     *
     * 这条规则是**本模块自定**（上游客户端只是把串原样 POST 给 setUsername，
     * 不做本地校验）；定这么一条是为了在打开对话框的当下就能给用户反馈，
     * 而不是等一次注定 4xx 的网络往返。
     */
    fun usernameProblem(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        if (v.length < USERNAME_MIN || v.length > USERNAME_MAX) return MSG_USERNAME_BAD
        if (v.any { it.isWhitespace() || it.isISOControl() }) return MSG_USERNAME_BAD
        return null
    }

    /** 生成本机私有 ID（36 位，[SponsorIdentity] 字符集）。 */
    fun generatePrivateId(): String = SponsorIdentity.generate()

    /**
     * **确保本机有一个私有 ID**（2026-10-31 用户：「应该是自动生成的 id」）。
     *
     * 首次进入菜单页时若还没有 ID，就生成一个写进去并返回；已有则原样返回。
     *
     * 为什么在这里自动生成而不是让用户点「随机生成」：
     * 私有 ID 是**提交/投票/看贡献数据的必要条件**，没有它整个账号面都是「未配置」。
     * 用户明确表示要自动生成，那就别让他先面对一个空状态。
     *
     * 写失败（键域被拒）时返回空串 —— 调用方据此显示「未配置」，不假装成功。
     */
    fun ensurePrivateId(): String {
        val current = Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID).trim()
        if (current.isNotEmpty()) return current
        val generated = generatePrivateId()
        return if (Prefs.putLocal(Prefs.K_SPONSOR_PRIVATE_ID, generated)) {
            Logger.i("sponsor", "private id auto-generated (${generated.length})")
            generated
        } else {
            Logger.w("sponsor", "private id auto-generate failed: key not writable")
            ""
        }
    }

    // ---- 对话框 ----------------------------------------------------------------






    /** 本地统计正文（把组装放在动作层，菜单只负责调用）。 */
    fun statsText(): String = SponsorFeature.localStatsText()


    /** 贡献数据缓存摘要（离线也显示上次结果）。 */
    fun contributionSummary(): String =
        Prefs.string(Prefs.K_SPONSOR_CONTRIBUTION_CACHE).trim().ifEmpty { SUMMARY_NO_CACHE }

    /**
     * 用户资料缓存摘要（2026-10-31 补）。
     *
     * 缓存是多行文本，但**菜单行只显示第一行**（用户名）—— 整段塞进 subtitle 会把行撑得
     * 很高，用户点「刷新用户资料」时才看完整内容。没有缓存时给一句提示。
     */
    fun userInfoSummary(): String {
        val raw = Prefs.string(Prefs.K_SPONSOR_USER_INFO_CACHE).trim()
        if (raw.isEmpty()) return SUMMARY_NO_CACHE
        // ★ 2026-11-01：旧格式缓存的第一行是「用户名：xxxx」（那其实是公开 ID），
        //   新版已不再输出这一行。这里做一次**兼容过滤**：若第一行以「用户名：」开头，
        //   说明是旧缓存，直接跳过它取下一行；全是旧格式就当作无缓存。
        val lines = raw.lines().filter { it.isNotBlank() }
        val fresh = lines.filterNot { it.startsWith("用户名：") || it.startsWith("公开 ID：") }
        if (fresh.isEmpty()) return SUMMARY_NO_CACHE
        return fresh.first().trim()
    }


    /** 纯函数：掩码摘要（空值 → [SUMMARY_UNSET]）。 */
    fun privateIdSummaryOf(raw: String?): String =
        SponsorIdentity.describe(raw).ifEmpty { SUMMARY_UNSET }


    /**
     * 保存公开用户名（内联输入框用，2026-11-01）。
     *
     * 与 [submitUsername] 的区别：这个是**给 `UiNode.Text.write` 用的一行式入口** ——
     * 输入框失焦时直接被调用，没有对话框能承载「正在提交…」这种中间态，
     * 所以门控失败只能靠 Toast。
     *
     * 行为：
     * - 本地不合规 ⇒ 只写本地（用户还在打字，别打断）；不合规值**不联网**；
     * - 合规且两道门都过 ⇒ 写本地 + 异步 `setUsername`，结果 Toast。
     */
    fun saveUsernameInline(raw: String) {
        val v = raw.trim()
        // 先落本地：用户看到的输入框内容必须与存储一致，否则下次刷新会「回弹」
        Prefs.putLocal(Prefs.K_SPONSOR_USERNAME, v)
        if (usernameProblem(v) != null) return
        if (!Prefs.bool(Prefs.K_SPONSOR_NET)) return
        if (!SponsorIdentity.isValid(Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID))) return
        SponsorFeature.setUsername(v) { msg -> SponsorNotice.toast(msg) }
    }

    /**
     * 公开 ID 短值（内联展示用，2026-11-01）。
     *
     * **只读缓存**：算不出来就返回空串（页面显示「计算中…」），绝不在这里跑 5000 轮 SHA-256
     * —— 菜单是主线程逐行构建的。真正的计算在 [warmPublicId] 的后台线程里。
     */
    fun publicIdShortCached(): String =
        SponsorIdentity.publicIdShortCached(Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID))

    /** 后台预热公开 ID（算完回调，调用方据此重绘）。 */
    fun warmPublicId(onDone: () -> Unit) {
        SponsorIdentity.warmPublicId(Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID), onDone)
    }

    /** 公开 ID 行摘要：有缓存显示前 16 位，没有就说「计算中」。 */
    fun publicIdSummaryInline(): String =
        publicIdShortCached().ifEmpty { SUMMARY_PUBLIC_ID_COMPUTING }


    /** 公开 ID 说明正文（纯函数，单测覆盖）。 */
    fun publicIdText(derived: String): String {
        val body = derived.ifEmpty { SUMMARY_UNSET }
        return "公开 ID = 把私有 ID 连续做 ${SponsorIdentity.HASH_ROUNDS} 次 SHA-256，得到 64 位十六进制串；" +
            "它是单向派生的，只用于对外展示。\n提交片段、拉取贡献数据时仍然只带私有 ID。\n\n当前公开 ID：\n$body"
    }


    // ---- 工具 ------------------------------------------------------------------

    private fun postOnMain(ctx: Context, onResult: (String) -> Unit, block: (Activity) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("sponsor", "account dialog: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching { block(host) }.onFailure {
                Logger.w("sponsor", "account dialog failed: ${it.javaClass.simpleName}")
                // 早期版本把「块内任何异常」都报成「当前界面不可用」（对抗审查 S1），
                // 那是句谎话 —— 界面明明在，是弹框本身炸了。
                onResult(MSG_DIALOG_FAILED)
            }
        }
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        var guard = 0
        while (c != null && guard++ < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }
}
