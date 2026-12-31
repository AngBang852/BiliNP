package com.bilipnp.app.core.config

import android.content.Context
import com.bilipnp.app.core.util.Logger
import java.io.File

/**
 * 「配置命令文件」—— 给**本机运维/真机验收**用的一行式配置通道。
 *
 * ## 为什么需要它
 *
 * 模块所有开关都在宿主设置页的菜单里，真机自动化/无 UI 场景（含验收）改一项配置要点七八次；
 * 而 `Prefs.applyRemote` 的广播通道被 `PREFS_SYNC` 权限保护（设计如此，adb shell 发不进来）。
 * 于是留一个**文件**通道：放在应用自身的外部私有目录
 * （`Android/data/<宿主包名>/files/bilipnp/`，与日志/配置备份同目录、同信任域）。
 *
 * ## 格式
 *
 * 文件：`<externalFilesDir>/bilipnp/bilipnp-reset.txt`
 * 每行一条：`#` 开头为注释，空行忽略。
 *
 * ```
 * # 删除键（回落代码默认值）
 * roam.hide_bottom_items
 * # 写入键（值按默认值表的类型归一，没有默认值则按四类标量原样）
 * roam.home_filter=true
 * roam.home.types=advertisement,live
 * ```
 *
 * ## 边界
 *
 * 1. 键必须在 [Prefs] 白名单内（`Prefs.remove` / `Prefs.putLocal` 各自复核）；
 * 2. 写入走 `Prefs.coerce` + `putLocal`，与「导入配置」同一条校验链（值域/长度/类型）；
 * 3. 执行后**立刻删除该文件**，一次生效，不会反复触发；
 * 4. 逐条记日志（只记键名与动作，不记值）。
 *
 * 与「导入配置」的关系：那条通道是用户在菜单里点的、整份 JSON 覆盖；本通道是无 UI 时按行改单个键，
 * 两者信任域相同（都在宿主自己的外部私有目录里）。
 */
internal object ConfigCommandFile {

    private const val DIR = "bilipnp"
    private const val FILE_NAME = "bilipnp-reset.txt"

    /** 单次最多处理的行数（防呆）。 */
    private const val MAX_LINES = 64

    /**
     * 若命令文件存在则执行，返回**生效的条目数**（删除或写入各算一条）。
     *
     * 失败一律只记日志：这条通道是运维便利，不该反过来把启动流程弄崩。
     */
    fun applyIfPresent(ctx: Context): Int {
        // 2026-12-30 审核修复（P3）：命令文件放在外部私有目录（Android/data/<宿主>/files/bilipnp），
        // 在 Android 10 及以下持存储权限的第三方也能写。虽然只允许白名单键、不能执行代码，
        // 仍收紧为「仅调试模式（maint.debug）生效」：Prefs.init 已把开关同步到 DebugMode，
        // 而本方法在 onHostReady 里于 Prefs.init 之后调用。
        if (!com.bilipnp.app.core.util.DebugMode.on) return 0
        val file = runCatching {
            File(ctx.getExternalFilesDir(null), "$DIR/$FILE_NAME")
        }.getOrNull() ?: return 0
        if (!file.isFile) return 0
        val lines = runCatching { file.readLines() }.getOrElse {
            Logger.w("config", "cmd-file read failed: ${it.javaClass.simpleName}")
            return 0
        }
        var done = 0
        for (raw in lines.take(MAX_LINES)) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) {
                // 没有 '=' ⇒ 删除该键
                if (Prefs.remove(line)) done++
                continue
            }
            val key = line.substring(0, eq).trim()
            val valueText = line.substring(eq + 1).trim()
            if (key.isEmpty()) continue
            // 按默认值表的类型解析文本（Boolean/Int/Long/String），再走 putLocal 的白名单与值域校验。
            if (Prefs.putLocalFromText(key, valueText)) {
                done++
            } else {
                Logger.w("config", "cmd-file entry rejected for $key")
            }
        }
        // 一次生效：无论成功几条都把文件删掉，避免同一条命令在每次启动重复执行。
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        Logger.i("config", "cmd-file applied entries=$done deleted=$deleted")
        return done
    }
}
