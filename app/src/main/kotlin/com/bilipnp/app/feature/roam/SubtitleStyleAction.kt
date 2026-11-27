package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.ui.nativeui.LocalFontPicker
import java.io.File

/**
 * 「自定义字幕样式」的动作层：颜色与字体路径这两个需要**文本输入**的项。
 *
 * `PrefKit` 里没有输入行（只有 switch/list/nav/cycle/info 六种），所以这两项走
 * `infoRowClickable` + 自建对话框，与 [ThemeColorAction] / [BottomBarAction] 同一套写法。
 *
 * 判定口径全在 [SubtitleStylePolicy] 的纯函数里（颜色解析、字体路径规整），这里只做
 * 「弹框 → 校验 → 落盘 → 回一句人话」。空输入一律 = **清除**（回到「不覆盖宿主原值」）；
 * 点「取消」不回调、不写键。
 */
internal object SubtitleStyleAction {

    const val TITLE_FILL = "字幕填充色"
    const val TITLE_STROKE = "字幕描边色"
    const val TITLE_FONT = "字幕字体文件"

    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLEAR = "清除"
    const val BUTTON_CANCEL = "取消"

    const val HINT_COLOR = "#AARRGGBB，例如 #FFFFD700"
    const val HINT_FONT = "/sdcard/fonts/xxx.ttf（空 = 跟随宿主）"

    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"
    const val MSG_BAD_COLOR = "格式不对：要 #RRGGBB 或 #AARRGGBB 十六进制"
    const val MSG_BAD_FONT = "字体文件不可用：要 /sdcard 下的 .ttf/.otf/.ttc/.otc，且文件存在"
    const val MSG_SAVED_COLOR = "颜色已保存，下次进入播放器生效"
    const val MSG_SAVED_FONT = "字体文件已保存，下次进入播放器生效"
    const val MSG_CLEARED = "已清除，改回跟随宿主"

    /** 输入判定三态（与 `ThemeColorPolicy.ColorVerdict` 同形）。 */
    internal enum class Verdict { OFF, BAD, OK }

    internal fun colorVerdict(raw: String?): Verdict {
        if (raw.isNullOrBlank()) return Verdict.OFF
        return if (SubtitleStylePolicy.parseColor(raw) == null) Verdict.BAD else Verdict.OK
    }

    internal fun fontVerdict(raw: String?): Verdict {
        if (raw.isNullOrBlank()) return Verdict.OFF
        return if (SubtitleStylePolicy.normalizeFontPath(raw).isEmpty()) Verdict.BAD else Verdict.OK
    }

    /** 统一存成 `#` 开头的大写 `#AARRGGBB`（用户写 6 位也补齐成不透明 8 位）。 */
    internal fun normalizeColor(raw: String?): String =
        SubtitleStylePolicy.parseColor(raw)?.let { SubtitleStylePolicy.formatColor(it) } ?: ""

    // ---- 弹框 -------------------------------------------------------------------

    fun promptColor(ctx: Context, key: String, title: String, onResult: (String) -> Unit) {
        promptText(ctx, title, HINT_COLOR, Prefs.string(key), onResult) { raw -> submitColor(key, raw) }
    }

    fun promptFontPath(ctx: Context, onResult: (String) -> Unit) {
        promptText(
            ctx,
            TITLE_FONT,
            HINT_FONT,
            Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE),
            onResult,
        ) { raw -> submitFont(raw) }
    }

    /**
     * 从**系统文件选择器**（SAF）挑字体（2026-10-31 用户：「字体文件要是系统文件选择器」）。
     *
     * 链路：`ACTION_OPEN_DOCUMENT` → [LocalFontPicker] 把选中字体复制到模块外部私有目录
     * （`Android/data/<pkg>/files/bilipnp/fonts/`，落在 `/storage/emulated/` 下，
     * 满足 [SubtitleStylePolicy.FONT_ROOTS] 的收敛）→ 写配置键。
     *
     * 拿不到 Activity 时退回旧的手打路径对话框，保证任何界面下都能设置。
     */
    /**
     * 字体行右侧显示什么（2026-10-31 用户：「小字说明都去掉」）。
     *
     * 只显示**当前值**：没设置 → 「跟随宿主」；设置了 → 文件名（不显示整条长路径，
     * 也不写任何操作说明）。
     */
    fun fontDisplayName(): String {
        val raw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE)
        if (raw.isBlank()) return "跟随宿主"
        return runCatching { File(raw).name }.getOrDefault("已选择")
    }

    fun pickFontFile(ctx: Context, onResult: (String) -> Unit) {
        val activity = resolveActivity(ctx)
        if (activity == null) {
            promptFontPath(ctx, onResult)
            return
        }
        LocalFontPicker.request(activity, REQ_FONT) { path ->
            if (path == null) {
                onResult("未选择字体文件")
            } else {
                val ok = Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE, path)
                onResult(if (ok) MSG_SAVED_FONT else MSG_SAVE_FAILED)
            }
        }
    }

    /** 本模块自用的字体选择请求码（与图片/导出的码段都隔开）。 */
    private const val REQ_FONT = 0x4F01

    /**
     * 通用单行输入框。三条出口都回调 [onResult]：保存 / 清除 → `submit` 的一行话；
     * 开不出框 → [MSG_NO_ACTIVITY]。点「取消」不回调。
     */
    private fun promptText(
        ctx: Context,
        title: String,
        hint: String,
        initial: String,
        onResult: (String) -> Unit,
        submit: (String?) -> String,
    ) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "subtitle_style: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val input = EditText(host).apply {
                    this.hint = hint
                    // ★ 两个标志分开放（审查 F7）：NO_SUGGESTIONS 属于 inputType 掩码，
                    // 而 IME_FLAG_NO_PERSONALIZED_LEARNING(0x1000000) 在 inputType 的
                    // 0x00ff0000 掩码之外 —— 混进 inputType 等于没写，必须放 imeOptions。
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    setText(initial)
                    setSelection(text?.length ?: 0)
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(title)
                    .setView(input)
                    .setPositiveButton(BUTTON_SAVE) { _, _ -> onResult(submit(input.text?.toString())) }
                    .setNeutralButton(BUTTON_CLEAR) { _, _ -> onResult(submit("")) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "subtitle_style dialog failed: ${it.javaClass.simpleName}")
                onResult(MSG_NO_ACTIVITY)
            }
        }
    }

    // ---- 落盘 -------------------------------------------------------------------

    /** 校验并写键：空 → 清除；合法 → 写规整值；非法 → 只报错。返回一行人话。 */
    internal fun submitColor(key: String, raw: String?): String = when (colorVerdict(raw)) {
        Verdict.OFF -> if (Prefs.putLocal(key, "")) MSG_CLEARED else MSG_SAVE_FAILED
        Verdict.BAD -> MSG_BAD_COLOR
        Verdict.OK -> {
            val normalized = normalizeColor(raw)
            if (normalized.isNotEmpty() && Prefs.putLocal(key, normalized)) {
                Logger.i("roam", "subtitle style color $key = $normalized")
                MSG_SAVED_COLOR
            } else {
                MSG_SAVE_FAILED
            }
        }
    }

    internal fun submitFont(raw: String?): String = when (fontVerdict(raw)) {
        Verdict.OFF ->
            if (Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE, "")) MSG_CLEARED else MSG_SAVE_FAILED
        Verdict.BAD -> MSG_BAD_FONT
        Verdict.OK -> {
            // ★ 只规范化一次（审查 F6）：判定与落盘之间文件可能被删/被换，
            //   normalizeFontPath 这时会返回空串 —— 绝不能把空串写进去还回「已保存」。
            val path = SubtitleStylePolicy.normalizeFontPath(raw)
            if (path.isEmpty()) {
                MSG_BAD_FONT
            } else if (Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE, path)) {
                Logger.i("roam", "subtitle font = ${File(path).name}")
                MSG_SAVED_FONT
            } else {
                MSG_SAVE_FAILED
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
