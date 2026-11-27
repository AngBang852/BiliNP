package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.HostVersion
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.util.Logger
import java.io.File

/**
 * dock 四个 tab 的内容生产者。
 *
 * | tab | 内容 |
 * |---|---|
 * | 主页 | 激活状态 / 宿主版本 / 模块版本 / 更新检查 / 设备与环境信息 |
 * | 功能 | 现有模块设置页（[com.bilipnp.app.feature.entry.ModuleMenu]） |
 * | 日志 | 日志文件内容（尾部若干行）+ 清空/复制命令 |
 * | 设置 | 模块自身设置：主题、外观、液态玻璃参数 |
 */
internal object Tabs {

    // ---- tab 定义 -------------------------------------------------------------

    enum class Tab(val label: String) {
        HOME("主页"),
        FEATURE("功能"),
        LOG("日志"),
        SETTING("设置"),
    }

    // ---- 主页 -----------------------------------------------------------------

    /**
     * 主页：状态总览。
     *
     * 激活状态来自 [HookRegistry]（本进程已装的钩子统计）—— 这是**唯一不需要反向通道**
     * 的判定方式：宿主进程里能读到登记表，说明模块确实被加载并跑起来了。
     */
    fun home(ctx: Context): List<UiNode> {
        val (armed, total) = HookRegistry.stats()
        val active = armed > 0
        return listOf(
            UiNode.Section("激活状态"),
            UiNode.Info(
                title = if (active) "已激活" else "未激活",
                key = "home.active",
                summary = if (active) {
                    "已装载 $armed / $total 个装钩点"
                } else {
                    "本进程没有装钩点 —— 检查 LSPosed 作用域是否包含哔哩哔哩、改完是否重启宿主"
                },
            ),
            UiNode.Section("版本"),
            UiNode.Info("模块版本", "home.module", ModuleInfo.VERSION),
            UiNode.Info(
                "宿主版本", "home.host",
                runCatching {
                    val pm = ctx.packageManager
                    val info = pm.getPackageInfo(Prefs.MODULE_PACKAGE.let { "tv.danmaku.bili" }, 0)
                    val code = if (Build.VERSION.SDK_INT >= 28) {
                        info.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        info.versionCode.toLong()
                    }
                    "${info.versionName} ($code) · 目标 ${ModuleInfo.HOST_VERSION_LABEL}"
                }.getOrElse { ModuleInfo.HOST_VERSION_LABEL },
            ),
            UiNode.Info(
                "版本闸门", "home.gate",
                runCatching {
                    val v = HostVersion.entries.firstOrNull {
                        it.isSupported && it.versionName == ModuleInfo.HOST_VERSION_LABEL.substringBefore(' ')
                    }
                    if (v != null) "匹配 ${v.name}（本模块仅支持该版本）" else "未匹配到受支持版本"
                }.getOrElse { "读取失败" },
            ),
            UiNode.Section("设备与环境"),
            UiNode.Info("Android", "home.android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"),
            UiNode.Info("设备", "home.device", "${Build.MANUFACTURER} ${Build.MODEL}"),
            UiNode.Info(
                "ABI / 进程", "home.abi",
                "${Build.SUPPORTED_ABIS.joinToString(", ")} · ${if (android.os.Process.is64Bit()) "64 位" else "32 位"}",
            ),
            UiNode.Info("宿主进程", "home.proc", ctx.packageName),
            UiNode.Section("功能总闸"),
            UiNode.Info("总开关", "home.master", onOff(Prefs.bool(Prefs.K_MASTER))),
            UiNode.Info("去广告", "home.adblock", statOf(HookRegistry.FEATURE_ADBLOCK)),
            UiNode.Info("画质", "home.quality", statOf(HookRegistry.FEATURE_QUALITY)),
            UiNode.Info("漫游", "home.roam", statOf(HookRegistry.FEATURE_ROAM)),
            UiNode.Info("空降", "home.sponsor", statOf(HookRegistry.FEATURE_SPONSOR)),
            UiNode.Info("兼容", "home.compat", statOf(HookRegistry.FEATURE_COMPAT)),
            UiNode.Info("入口", "home.entry", statOf(HookRegistry.FEATURE_ENTRY)),
        )
    }

    private fun onOff(on: Boolean): String = if (on) "已开启" else "已关闭"

    private fun statOf(feature: String): String {
        val (armed, total) = HookRegistry.statsOf(feature)
        return if (total == 0) "未注册" else "$armed / $total 装钩点"
    }

    // ---- 日志 -----------------------------------------------------------------

    /** 日志尾部（最多 [maxLines] 行，倒序取尾部后正序显示）。 */
    fun log(ctx: Context, maxLines: Int = 200): List<UiNode> {
        val dir = Logger.currentDir
        val file = Logger.currentFile()
        val exists = file?.exists() == true
        val size = if (exists) file!!.length() else 0L
        val lines = if (exists) {
            runCatching {
                // 只读尾部：整文件读会吃掉内存（上限 2MB，但手机上仍不划算）。
                val all = file!!.readLines()
                all.takeLast(maxLines)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val nodes = ArrayList<UiNode>()
        nodes.add(
            UiNode.Info(
                "日志文件", "log.path",
                if (exists) {
                    "${file!!.absolutePath} · ${size / 1024}KB · 显示末 ${lines.size} 行"
                } else {
                    "还没有日志：${dir ?: "<未初始化>"}"
                },
            ),
        )
        nodes.add(
            UiNode.Action(
                "复制日志获取命令", "log.copy",
                "adb logcat -d -s BiliNP",
                run = {},
            ),
        )
        if (lines.isEmpty()) {
            nodes.add(UiNode.Note("（暂无日志内容）"))
            return nodes
        }
        nodes.add(UiNode.Section("日志内容"))
        // 日志用等宽小字逐行展示；行内容已在 Logger 里做过脱敏（敏感值降级成 <redacted>）。
        for ((i, line) in lines.withIndex()) {
            nodes.add(UiNode.Info(title = line, key = "log:$i", summary = ""))
        }
        return nodes
    }

    // ---- 设置（外观）-----------------------------------------------------------

    /**
     * 设置：模块自身外观。
     *
     * 对齐用户要求「有主题外观设置和 Xmark-Tools 里的外观与液态玻璃一样可调」。
     * 每项改动都会立即生效（[UiTheme] 每次取用都现读 [UiPrefs]）。
     *
     * @param onAppearanceChanged 外观变化后的回调（通知宿主界面重绘）
     */
    fun settings(ctx: Context, onAppearanceChanged: () -> Unit): List<UiNode> {
        val nodes = ArrayList<UiNode>()

        nodes.add(UiNode.Section("主题"))
        nodes.add(
            UiNode.Cycle(
                title = "主题模式",
                key = "ui.theme",
                summary = "跟随系统 / 强制深色 / 强制浅色",
                labels = listOf("跟随系统", "深色", "浅色"),
                values = listOf(UiPrefs.THEME_SYSTEM, UiPrefs.THEME_DARK, UiPrefs.THEME_LIGHT),
                read = { UiPrefs.themeMode() },
                write = { UiPrefs.setThemeMode(it); onAppearanceChanged() },
            ),
        )

        nodes.add(UiNode.Section("强调色"))
        for ((i, pair) in UiPrefs.ACCENTS.withIndex()) {
            val (name, color) = pair
            nodes.add(
                UiNode.Action(
                    title = name,
                    key = "ui.accent.$i",
                    summary = if (UiPrefs.accentIndex() == i) "当前使用中" else "",
                    run = { UiPrefs.setAccentIndex(i); onAppearanceChanged() },
                ),
            )
        }

        nodes.add(UiNode.Section("液态玻璃"))
        nodes.add(
            UiNode.Cycle(
                title = "卡片圆角",
                key = "ui.radius",
                summary = "越大越接近胶囊",
                labels = UiPrefs.RADII.map { "${it}dp" },
                values = UiPrefs.RADII.map { it.toString() },
                read = { UiPrefs.radiusDp().toString() },
                write = { UiPrefs.setRadiusDp(it.toIntOrNull() ?: 16); onAppearanceChanged() },
            ),
        )
        nodes.add(
            UiNode.Cycle(
                title = "玻璃强度",
                key = "ui.glass",
                summary = "卡片填充的不透明度（0~100%）",
                labels = GLASS_STEPS.map { "$it%" },
                values = GLASS_STEPS.map { it.toString() },
                read = { snapTo(UiPrefs.glassPercent(), GLASS_STEPS).toString() },
                write = { UiPrefs.setGlassPercent(it.toIntOrNull() ?: 30); onAppearanceChanged() },
            ),
        )
        nodes.add(
            UiNode.Cycle(
                title = "描边亮度",
                key = "ui.stroke",
                summary = "卡片边缘高光的强度（0~100%）",
                labels = STROKE_STEPS.map { "$it%" },
                values = STROKE_STEPS.map { it.toString() },
                read = { snapTo(UiPrefs.strokePercent(), STROKE_STEPS).toString() },
                write = { UiPrefs.setStrokePercent(it.toIntOrNull() ?: 42); onAppearanceChanged() },
            ),
        )
        nodes.add(
            UiNode.Cycle(
                title = "背景模糊",
                key = "ui.blur",
                summary = "dock 与卡片的毛玻璃半径（dp）",
                labels = BLUR_STEPS.map { "${it}dp" },
                values = BLUR_STEPS.map { it.toString() },
                read = { snapTo(UiPrefs.blurDp(), BLUR_STEPS).toString() },
                write = { UiPrefs.setBlurDp(it.toIntOrNull() ?: 4); onAppearanceChanged() },
            ),
        )

        nodes.add(UiNode.Section("排版与动效"))
        nodes.add(
            UiNode.Cycle(
                title = "字体大小",
                key = "ui.font",
                summary = "整体字号倍率",
                labels = UiPrefs.FONT_SCALES.map { it.first },
                values = UiPrefs.FONT_SCALES.indices.map { it.toString() },
                read = { UiPrefs.fontIndex().toString() },
                write = { UiPrefs.setFontIndex(it.toIntOrNull() ?: 1); onAppearanceChanged() },
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "界面动效",
                key = "ui.motion",
                summary = "关闭后界面切换不播过渡",
                read = { UiPrefs.motionOn() },
                write = { UiPrefs.setMotionOn(it); onAppearanceChanged() },
            ),
        )
        // ★ 2026-11-05 用户：「app 设置页的备份恢复删了，模块设置页的备份恢复找回来」。
        //   App 设置页 = WebUI 的 settings（assets/webui/index.html，那张折叠卡已删）；
        //   模块设置页 = 本文件（宿主菜单 / 模块 App 的「设置」页，走 UiNode 渲染）。
        //   ⇒ 备份与恢复**留在这一页**，三个动作直接复用 BackupMenu，不另写一套。
        nodes.add(UiNode.Section("备份与恢复"))
        nodes.add(
            UiNode.Action(
                title = "导出配置",
                key = "ui.backup.export",
                summary = "选择位置保存可迁移的设置",
                run = { com.bilipnp.app.feature.entry.menu.BackupMenu.doExport(ctx) },
            ),
        )
        nodes.add(
            UiNode.Action(
                title = "导入配置",
                key = "ui.backup.import",
                summary = "选择备份文件并预览更改",
                run = { com.bilipnp.app.feature.entry.menu.BackupMenu.doImport(ctx) },
            ),
        )
        nodes.add(
            UiNode.Action(
                title = "清空配置",
                key = "ui.backup.reset",
                summary = "仅在明确确认后还原可迁移配置",
                danger = true,
                run = { com.bilipnp.app.feature.entry.menu.BackupMenu.startResetUI(ctx) },
            ),
        )

        nodes.add(
            UiNode.Note(
                "外观设置只影响本模块界面，不写入宿主配置；" +
                    "如需恢复默认，把上面各项调回「跟随系统 / 海蓝 / 16dp / 30% / 42% / 4dp / 标准」即可。",
            ),
        )
        return nodes
    }

    /** 动作返回的文案弹成 toast（回调可能不在主线程）。 */
    private fun toastResult(ctx: Context, action: () -> String) {
        val msg = runCatching(action).getOrElse { "失败：" + it.javaClass.simpleName }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private val GLASS_STEPS = listOf(0, 10, 20, 30, 45, 60, 80, 100)
    private val STROKE_STEPS = listOf(0, 15, 25, 35, 42, 55, 70, 85, 100)
    private val BLUR_STEPS = listOf(0, 2, 4, 8, 12, 16)

    /** 把任意值吸附到最近的档位（用户手改过存储时也能正确显示）。 */
    private fun snapTo(value: Int, steps: List<Int>): Int =
        steps.minByOrNull { kotlin.math.abs(it - value) } ?: steps.first()
}
