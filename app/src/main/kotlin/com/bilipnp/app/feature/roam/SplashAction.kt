package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 启动图 / 启动 Logo 两项的输入型动作层（site 54 的菜单侧）。
 *
 * 两个键都是「URL 非空即生效、清空即恢复」，所以输入框只有三个出口：
 * 保存（合法 URL）、清除（空串）、取消（不改）。
 */
internal object SplashAction {

    const val TITLE_LOGO = "选择启动页 Logo"
    const val TITLE_IMAGE = "选择启动图"
    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLEAR = "清除"
    const val BUTTON_CANCEL = "取消"

    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"
    const val MSG_BAD_URL = "只接受 http:// 或 https:// 开头的图片地址"
    const val MSG_SAVED = "已保存，下次启动生效"
    const val MSG_CLEARED = "已清除，改回宿主自带图片"

    /** 输入判定：空 = 清除，合法 http(s) = 保存，其余 = 非法。 */
    enum class Verdict { CLEAR, BAD, OK }

    fun urlVerdict(raw: String?): Verdict = when {
        raw.isNullOrBlank() -> Verdict.CLEAR
        SplashPolicy.isValidUrl(raw) -> Verdict.OK
        else -> Verdict.BAD
    }

    /** 纯函数（只依赖 [Prefs]）：把输入落到指定键，返回给人看的一句话。 */
    fun submit(key: String, raw: String?): String = when (urlVerdict(raw)) {
        Verdict.CLEAR -> {
            // ★ 2026-12-06：清空启动图时必须连动图一起清 —— 否则 `image.mp4` 还在，
            //   下次重新「应用动图」会直接播上一次留下的那段视频。
            if (key == Prefs.K_ROAM_SPLASH_IMAGE_URL) runCatching { SplashFeature.clearMotion() }
            if (Prefs.putLocal(key, "")) MSG_CLEARED else MSG_SAVE_FAILED
        }
        Verdict.BAD -> MSG_BAD_URL
        Verdict.OK -> if (Prefs.putLocal(key, SplashPolicy.normalizeUrl(raw))) MSG_SAVED
        else MSG_SAVE_FAILED
    }

    fun promptLogo(ctx: Context, onResult: (String) -> Unit) =
        promptPicker(ctx, Prefs.K_ROAM_SPLASH_LOGO_URL, TITLE_LOGO, onResult)

    fun promptImage(ctx: Context, onResult: (String) -> Unit) =
        promptPicker(ctx, Prefs.K_ROAM_SPLASH_IMAGE_URL, TITLE_IMAGE, onResult)

    /**
     * **直接弹系统图库**，不再先弹「重选 / 恢复默认」对话框
     * （2026-11-12 用户：「点选择本地图片按钮就不要那个对话框了直接弹本地图库选择就行了」）。
     *
     * 回调带 `ok`：**取消时不能当成"选了一张图"** —— 用户报过
     * 「我都没选直接返回了，列表里还加上本地文件启动图」。
     */
    fun promptImageDirect(ctx: Context, onResult: (Boolean, String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult(false, MSG_NO_ACTIVITY)
                return@post
            }
            val act = host as? Activity
            if (act == null) {
                onResult(false, MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                com.bilipnp.app.feature.picker.SplashImagePicker.request(
                    act,
                    com.bilipnp.app.feature.picker.SplashImagePicker.SLOT_IMAGE,
                ) { picked ->
                    Handler(Looper.getMainLooper()).post {
                        if (picked == null) {
                            onResult(false, "已取消")
                            return@post
                        }
                        val ok = Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, picked)
                        // ★ 2026-12-06：重选本地静图 = 明确不要动图了，连 mp4 一起清，
                        //   否则标记还在、文件还在，下次启动又播上一张动图。
                        if (ok) runCatching { SplashFeature.clearMotion() }
                        Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
                        onResult(
                            ok,
                            if (ok) "已选用本地图片，并已打开替换开关（重启后生效）"
                            else "保存失败（配置写入被拒）",
                        )
                    }
                }
            }.onFailure { onResult(false, MSG_NO_ACTIVITY) }
        }
    }

    /**
     * 2026-11-08 用户：「怎么还能输地址啊？」——去掉手动输入 URL，
     * 点这一行**直接打开系统图片选择器**；只有已经设置过时才先问一句（重选/恢复默认）。
     */
    fun promptPicker(ctx: Context, key: String, title: String, onResult: (String) -> Unit) {
        postOnMain(ctx, onResult) { host ->
            val act = resolveActivity(host) as? Activity
            if (act == null) {
                onResult(MSG_NO_ACTIVITY)
                return@postOnMain
            }
            val slot = if (key == Prefs.K_ROAM_SPLASH_LOGO_URL) {
                com.bilipnp.app.feature.picker.SplashImagePicker.SLOT_LOGO
            } else {
                com.bilipnp.app.feature.picker.SplashImagePicker.SLOT_IMAGE
            }
            val current = Prefs.string(key)
            if (current.isBlank()) {
                pick(act, key, slot, onResult)
                return@postOnMain
            }
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle(title)
                .setMessage("当前：已选择图片\n可以重新选一张，或恢复宿主默认。")
                .setPositiveButton("重新选择") { _, _ -> pick(act, key, slot, onResult) }
                .setNeutralButton("恢复默认") { _, _ ->
                    val onKey = onKeyOf(key)
                    Prefs.putLocal(key, "")
                    Prefs.putLocal(onKey, false)
                    // ★ 2026-12-06：恢复宿主默认 = 动图也不再播，连 mp4 一起清。
                    if (key == Prefs.K_ROAM_SPLASH_IMAGE_URL) {
                        runCatching { SplashFeature.clearMotion() }
                    }
                    onResult("已恢复宿主默认（重启后生效）")
                }
                .setNegativeButton(BUTTON_CANCEL, null)
                .show()
        }
    }

    /** 打开系统图片选择器并落库（v4：picker 直接返回存储值，原样写入配置）。 */
    private fun pick(act: Activity, key: String, slot: Int, onResult: (String) -> Unit) {
        com.bilipnp.app.feature.picker.SplashImagePicker
            .request(act, slot) { picked ->
                Handler(Looper.getMainLooper()).post {
                    if (picked == null) {
                        onResult("没有选到图片（取消或文件不是图片）")
                        return@post
                    }
                    val ok = Prefs.putLocal(key, picked)
                    if (ok && key == Prefs.K_ROAM_SPLASH_IMAGE_URL) {
                        runCatching { SplashFeature.clearMotion() }
                    }
                    Prefs.putLocal(onKeyOf(key), true)
                    onResult(
                        if (ok) "已选用本地图片，并已打开替换开关（重启后生效）"
                        else "保存失败（配置写入被拒）",
                    )
                }
            }
    }

    private fun onKeyOf(key: String): String =
        if (key == Prefs.K_ROAM_SPLASH_LOGO_URL) {
            Prefs.K_ROAM_SPLASH_LOGO_ON
        } else {
            Prefs.K_ROAM_SPLASH_IMAGE_ON
        }

    private fun postOnMain(ctx: Context, onResult: (String) -> Unit, block: (Context) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching { block(host) }.onFailure { onResult(MSG_NO_ACTIVITY) }
        }
    }

    /** 沿 ContextWrapper 上溯找 Activity（找不到就报「界面不可用」，不崩）。 */
    private fun resolveActivity(ctx: Context?): Context? {
        var current = ctx
        var depth = 0
        while (current is ContextWrapper && depth < 8) {
            if (current is android.app.Activity) return current
            current = current.baseContext
            depth++
        }
        return null
    }
}
