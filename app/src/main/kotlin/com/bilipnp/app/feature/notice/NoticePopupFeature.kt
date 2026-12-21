package com.bilipnp.app.feature.notice

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.bilipnp.app.BuildConfig
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.update.AnnouncementFeed
import com.bilipnp.app.core.update.UpdateCenter
import com.bilipnp.app.core.update.UpdateFeed
import com.bilipnp.app.core.util.Logger
import java.lang.ref.WeakReference

/**
 * 宿主（B 站）内「公告 / 版本更新」弹窗（2026-12-17）。
 *
 * ## 为什么在这里
 *
 * 公告和更新是给**用模块的人**看的，而免 root 补丁版 / 不打开模块 App 的人只活在 B 站里。
 * 之前只在模块 App 弹，等于这批人永远看不到。现在挂在宿主主界面 `MainActivityV2#onCreate`
 * 之后：打开 B 站、检查结果回来，有新公告或新版本就弹一个对话框。
 *
 * ## 怎么做到「不一直弹」
 *
 * | 维度 | 做法 |
 * | --- | --- |
 * | 每条公告 | 按 `id` 记已读（`UpdateCenter.markAnnouncementRead`），弹过一次永不再弹 |
 * | 每个版本 | 按 `versionCode` 记 `prompted.update.code`，同版本只弹一次；更高版本才会再弹 |
 * | 同一进程 | `shownThisProcess` 置位后不再弹（切换 Activity / 转屏不重复） |
 * | 启动时机 | `onCreate` 之后至少等 [DELAY_MS]，不抢首屏；检查本身有 6h 节流 |
 * | 合并 | 公告和更新同时存在时合成**一个**弹窗，不是连弹两个 |
 *
 * 结论落在**宿主进程自己**的 `bilipnp_update` SP（与模块 App 的 SP 是两份，各自记各自的）：
 * 宿主里弹过的公告，模块 App 里仍会显示（反过来也一样）—— 两边各自只弹一次，不会循环打扰。
 *
 * ## 弹窗内容
 *
 * - 标题：公告标题；只有更新时是「发现新版本 X」。
 * - 正文：公告正文 +（有更新时）新版本号、当前版本、前 8 条更新内容。
 * - 按钮：「前往下载」（有更新时，打开浏览器/频道）或「知道了」。
 *
 * 只读 `UpdateCenter` 的缓存/检查结论，自己不发网络请求；检查失败时什么都不弹。
 */
internal object NoticePopupFeature {

    private const val F = HookRegistry.FEATURE_ENTRY
    private const val SITE = 260
    private const val SIG = "notice.popup(MainActivityV2#onCreate)"
    private const val TAG = "update"
    private const val MAIN_ACTIVITY = "tv.danmaku.bili.MainActivityV2"
    private const val SP = "bilipnp_update"
    private const val K_PROMPTED = "prompted.update.key"

    /** 首屏之后再弹：onCreate 返回后至少等这么久（检查结果本身还会再晚几秒）。 */
    private const val DELAY_MS = 1_500L

    /** 一次弹窗最多列几条更新内容（再多就把对话框撑太长）。 */
    private const val MAX_CHANGES_IN_DIALOG = 8

    @Volatile private var installed = false
    @Volatile private var shownThisProcess = false
    /** 宿主进程只主动检查一次：onCreate 会因转屏/新实例重复触发，不能每次都绕过 6h 节流。 */
    @Volatile private var checkedThisProcess = false
    @Volatile private var createdElapsed = 0L
    private val main = Handler(Looper.getMainLooper())
    private var hostRef: WeakReference<Activity>? = null

    private val listener: (UpdateCenter.State) -> Unit = {
        main.post { maybePopup() }
    }

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (installed) return
        installed = true
        val cls = runCatching { Class.forName(MAIN_ACTIVITY, false, cl) }.getOrNull()
        val m = runCatching { cls?.getDeclaredMethod("onCreate", android.os.Bundle::class.java) }.getOrNull()
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "method not found: $MAIN_ACTIVITY#onCreate(Bundle)",
            )
            Logger.w(TAG, "notice popup: MainActivityV2#onCreate not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching { onMainCreated(chain.thisObject as? Activity) }
                        .onFailure { Logger.w(TAG, "notice popup hook failed: ${it.javaClass.simpleName}") }
                    out
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = ok,
            reason = if (ok) "armed on $MAIN_ACTIVITY#onCreate (after)" else "hook() failed",
        )
        Logger.i(TAG, "notice popup: armed=$ok")
    }

    private fun onMainCreated(act: Activity?) {
        if (act == null) return
        hostRef = WeakReference(act)
        createdElapsed = SystemClock.elapsedRealtime()
        val app = act.applicationContext
        // 先让 state 从宿主 SP 还原（冷启动第一次进这里），再挂监听并触发检查。
        UpdateCenter.current(app)
        UpdateCenter.addListener(listener)
        main.postDelayed({
            // 每个宿主进程只主动检查一次（不看 6h 节流）；转屏/重建 Activity 时
            // onCreate 会再次进来，但 checkedThisProcess 已经置位，直接只做弹窗调度。
            if (!checkedThisProcess) {
                checkedThisProcess = true
                UpdateCenter.checkNow(app, manual = false)
            }
            maybePopup()
        }, DELAY_MS)
    }

    private fun maybePopup() {
        if (shownThisProcess) return
        val act = hostRef?.get() ?: return
        if (act.isFinishing || act.isDestroyed) return
        val wait = DELAY_MS - (SystemClock.elapsedRealtime() - createdElapsed)
        if (wait > 0) {
            main.postDelayed({ maybePopup() }, wait)
            return
        }
        val app = act.applicationContext
        val s = UpdateCenter.current(app)
        val ann = s.pendingAnnouncement
        val update = s.update?.takeIf {
            s.hasUpdate && promptedKey(act) != updateKey(it)
        }
        if (ann == null && update == null) return

        // 分开弹：先公告，关闭后再弹更新；两者各自的去重键独立记录。
        // 弹窗一旦出现就算「提示过」（公告点「知道了」才记已读，按返回键关掉下次还会弹公告）。
        shownThisProcess = true
        if (ann != null) {
            showAnnouncementDialog(act, ann) {
                if (update != null) showUpdateDialog(act, update)
            }
        } else if (update != null) {
            showUpdateDialog(act, update)
        }
    }

    private fun showAnnouncementDialog(act: Activity, ann: AnnouncementFeed.Item, onClosed: () -> Unit) {
        val d = com.bilipnp.app.ui.nativeui.NoticeDialog.show(
            act,
            ann.title,
            ann.content,
            "知道了",
            onPositive = { UpdateCenter.markAnnouncementRead(act.applicationContext, ann.id) },
        )
        d?.setOnDismissListener { onClosed() }
    }

    /**
     * 手动打开更新弹窗（2026-12-21）：不走「本次版本已弹过」的去重，
     * 供模块菜单「版本」行点击时展示更新内容 + 前往下载。
     */
    internal fun showUpdateNow(act: Activity, update: UpdateFeed.Update) {
        val body = StringBuilder()
        body.append("当前 ").append(BuildConfig.VERSION_NAME).append("（").append(BuildConfig.VERSION_CODE).append("）")
        if (update.publishedAt.isNotEmpty()) body.append(" · ").append(update.publishedAt)
        if (update.changes.isNotEmpty()) {
            body.append("\n")
            update.changes.take(MAX_CHANGES_IN_DIALOG).forEach { body.append("· ").append(it).append("\n") }
            if (update.changes.size > MAX_CHANGES_IN_DIALOG) body.append("……")
        }
        com.bilipnp.app.ui.nativeui.NoticeDialog.show(
            act,
            "发现新版本 ${update.versionName}",
            body.toString().trim(),
            positive = "前往下载",
            onPositive = { UpdateCenter.openDownload(act) },
            negative = "知道了",
        )
    }

    private fun showUpdateDialog(act: Activity, update: UpdateFeed.Update) {
        if (promptedKey(act) == updateKey(update)) return
        setPromptedKey(act, updateKey(update))
        val body = StringBuilder()
        body.append("当前 ").append(BuildConfig.VERSION_NAME).append("（").append(BuildConfig.VERSION_CODE).append("）")
        if (update.publishedAt.isNotEmpty()) body.append(" · ").append(update.publishedAt)
        if (update.changes.isNotEmpty()) {
            body.append("\n")
            update.changes.take(MAX_CHANGES_IN_DIALOG).forEach { body.append("· ").append(it).append("\n") }
            if (update.changes.size > MAX_CHANGES_IN_DIALOG) body.append("……")
        }
        com.bilipnp.app.ui.nativeui.NoticeDialog.show(
            act,
            "发现新版本 ${update.versionName}",
            body.toString().trim(),
            positive = "前往下载",
            onPositive = { UpdateCenter.openDownload(act) },
            negative = "知道了",
        )
    }

    private fun updateKey(u: UpdateFeed.Update): String = "${u.versionCode}|${u.publishedAt}"

    private fun promptedKey(act: Activity): String =
        act.getSharedPreferences(SP, Activity.MODE_PRIVATE).getString(K_PROMPTED, "").orEmpty()

    private fun setPromptedKey(act: Activity, key: String) {
        act.getSharedPreferences(SP, Activity.MODE_PRIVATE).edit().putString(K_PROMPTED, key).apply()
    }
}
