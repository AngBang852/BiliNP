package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.ContextWrapper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.patcher.PatchController
import com.bilipnp.app.patcher.PatchTarget
import com.bilipnp.app.patcher.PatchTargets
import java.util.Locale

/**
 * 模块 App「功能」页：免 root 打包（第三注入方案）的流程入口。
 *
 * 顶部下拉菜单选择「适配目标」（数据源 [PatchTargets.ALL]，以后加适配版本只加数据）；
 * 其余文案与按钮不写死任何版本号。界面只做三件事：选目标/APK → 看校验结论与进度 →
 * 打包完成后安装。重活全部在 [PatchController] 的后台线程里。
 */
internal class PatchFeatureScreen(
    private val ctx: Context,
    statusInset: Int = 0,
) {
    private val page = NativeUi.page(ctx, UiTheme.DOCK_HEIGHT + 40)
    private val scroll: ScrollView = page.first
    private val column: LinearLayout = page.second
    private val root = FadeHeaderScaffold(
        ctx, scroll, scroll,
        FeatureOverview.header(ctx, "功能", "", null, sharedActions = false),
        statusInset,
    )

    private val rows = SettingsRows(ctx)
    private val targetMenu = AnchoredLogMenu(ctx)
    private val targetHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val coexistHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    /** 纯净图标开关的容器（busy 时整行置灰，与共存版行同口径）。 */
    private val iconHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private var renderedCoexist: Boolean? = null
    private var renderedBusy: Boolean? = null
    private var renderedHideLauncher: Boolean? = null
    private val coexistHelp = NativeUi.text(ctx, "", UiTokens.FS_XS, NativeUi.Tone.MUTED)

    private val infoView: TextView = NativeUi.text(ctx, "", 13f, NativeUi.Tone.MAIN)
    private val statusView: TextView = NativeUi.text(ctx, "", 12f, NativeUi.Tone.MUTED)
    private val progressView: TextView = NativeUi.text(ctx, "", 12f, NativeUi.Tone.ACCENT)
    /** 校验 APK 阶段（busy 且未开始打包）的 Material 3 Expressive LoadingIndicator（形状扭动）。 */
    private val waveView = PatchWaveView(ctx).apply {
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = NativeUi.px(ctx, 12) }
    }
    /** 打包阶段（重打包/签名）的 Material 3 Expressive 线性波浪进度条（LinearWavyProgressIndicator）。 */
    private val wavyView = PatchWavyLineView(ctx).apply {
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = NativeUi.px(ctx, 6) }
    }
    private val pickButton = NativeUi.button(ctx, "选择 APK", false) {
        hostActivity()?.let { PatchController.requestPick(it) }
    }
    private val patchButton = NativeUi.button(ctx, "开始打包", true) {
        hostActivity()?.let { PatchController.startPatch(it) }
    }
    private val installButton = NativeUi.button(ctx, "安装补丁版", true) {
        hostActivity()?.let { PatchController.install(it) }
    }
    private val listener: (PatchController.State) -> Unit = { render(it) }
    private var closed = false
    private var renderedTarget: PatchTarget? = null

    init {
        buildCards()
    }

    private fun hostActivity(): android.app.Activity? {
        var c: Context? = ctx
        while (c != null && c !is android.app.Activity) {
            c = (c as? ContextWrapper)?.baseContext
        }
        return c as? android.app.Activity
    }

    private fun buildCards() {
        val card = NativeUi.card(ctx, "免 root 打包")
        card.addView(targetHolder)
        card.addView(coexistHolder)
        card.addView(iconHolder)
        renderIconRow()
        card.addView(
            NativeUi.text(
                ctx,
                "把哔哩NP 运行时注入官方哔哩哔哩 APK 并重签名，产出可独立安装的包。",
                13f, NativeUi.Tone.MUTED,
            ).apply { setPadding(0, 0, 0, NativeUi.px(ctx, 10)) }
        )
        val buttons = NativeUi.row(ctx)
        buttons.addView(pickButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(
            patchButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = NativeUi.px(ctx, 8)
            },
        )
        card.addView(buttons)
        card.addView(infoView.apply { setPadding(0, NativeUi.px(ctx, 10), 0, 0) })
        card.addView(statusView.apply { setPadding(0, NativeUi.px(ctx, 6), 0, 0) })
        card.addView(waveView)
        card.addView(wavyView)
        card.addView(progressView.apply { setPadding(0, NativeUi.px(ctx, 6), 0, 0) })
        column.addView(card)

        val outCard = NativeUi.card(ctx, "产物")
        outCard.addView(installButton)
        outCard.addView(
            NativeUi.note(
                ctx,
                "保存到 Download/BiliNP/，点上方按钮安装。",
            )
        )
        column.addView(outCard)

        val tip = NativeUi.card(ctx, "打包前必看")
        tip.addView(NativeUi.note(ctx, "① 先从上方下拉菜单选择适配目标，再选择对应的官方原版 APK。"))
        tip.addView(NativeUi.note(ctx, "② 重签名与官方证书不同：安装前先卸载官方 B 站，会清掉登录与缓存。"))
        tip.addView(NativeUi.note(ctx, "③ 已打过补丁的包会被拒绝；请使用官方原版 APK。"))
        tip.addView(NativeUi.note(ctx, "④ 250MB+ 的包复制、重打包与签名要几十秒，期间别锁屏或杀掉本应用。"))
        tip.addView(NativeUi.note(ctx, "⑤ 装好后功能配置在 B 站的「设置 → 哔哩NP」里管理；不要再把 B 站加进 LSPosed 作用域。"))
        column.addView(tip)
    }

    private fun renderTargetRow(target: PatchTarget) {
        targetHolder.removeAllViews()
        targetHolder.addView(
            rows.choice("patch:target", "build", "适配目标", target.label, "") { anchor ->
                openTargetMenu(anchor)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun renderCoexistRow(enabled: Boolean) {
        coexistHolder.removeAllViews()
        val view = rows.toggle(
            "patch:coexist",
            "module",
            "构建共存版",
            "自定义 15 字符包名，可与官方版/补丁版同时安装",
            enabled,
        ) { on -> PatchController.setCoexist(on) }
        if (PatchController.state.busy) {
            view.isEnabled = false
            view.alpha = 0.5f
        }
        coexistHolder.addView(
            view,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (enabled) {
            val input = EditText(UiTheme.controlContext(ctx)).apply {
                hint = "共存包名"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                filters = arrayOf(InputFilter.LengthFilter(15))
                setText(PatchController.state.coexistPackage)
                setSelection(text.length)
                if (PatchController.state.busy) {
                    isEnabled = false
                    alpha = 0.5f
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        PatchController.setCoexistPackage(s?.toString().orEmpty())
                    }
                })
            }
            coexistHolder.addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = NativeUi.px(ctx, 8) },
            )
            coexistHolder.addView(
                coexistHelp,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = NativeUi.px(ctx, 4) },
            )
        }
    }

    /**
     * 「桌面不显示图标」开关（默认关）。
     *
     * 关：manifest 完全不动，桌面图标就是 B 站官方原版（打包不再替换任何图标资源）。
     * 开：去掉 manifest 里 MAIN+LAUNCHER 的 LAUNCHER category，桌面/启动器不再列出补丁版；
     *     进入方式改成模块 App 首页的「打开哔哩哔哩」（见 `core/util/HostLaunch`）。
     */
    private fun renderIconRow() {
        iconHolder.removeAllViews()
        val view = rows.toggle(
            "patch:hide-launcher",
            "module",
            "桌面不显示图标",
            "关闭（默认）= 桌面图标与官方版一致；开启 = 补丁版不在桌面出现，从模块 App 首页的「打开哔哩哔哩」进入",
            PatchController.state.hideLauncher,
        ) { on -> PatchController.setHideLauncher(on) }
        if (PatchController.state.busy) {
            view.isEnabled = false
            view.alpha = 0.5f
        }
        iconHolder.addView(
            view,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun openTargetMenu(anchor: View) {        if (closed || !anchor.isAttachedToWindow) return
        if (PatchController.state.busy) return
        val current = PatchController.state.target
        targetMenu.dismiss()
        val items = PatchTargets.ALL.map { t ->
            AnchoredLogMenu.Item(t.label, selected = t.id == current.id) {
                targetMenu.dismiss()
                PatchController.selectTarget(ctx.applicationContext, t)
            }
        }
        targetMenu.showOptions(anchor, "patch:target", items)
    }

    fun build(): FadeHeaderScaffold {
        PatchController.setListener(listener)
        return root
    }

    private fun render(s: PatchController.State) {
        if (closed) return
        if (renderedTarget != s.target) {
            renderedTarget = s.target
            renderTargetRow(s.target)
        }
        if (renderedCoexist != s.coexist || renderedBusy != s.busy) {
            renderedCoexist = s.coexist
            renderedBusy = s.busy
            renderCoexistRow(s.coexist)
        }
        if (renderedHideLauncher != s.hideLauncher || renderedBusy != s.busy) {
            renderedHideLauncher = s.hideLauncher
            renderIconRow()
        }
        if (s.coexist) {
            val valid = PatchController.isValidCoexistPackage(s.coexistPackage)
            coexistHelp.text = if (valid) {
                "与官方包名等长（15 个 ASCII 字符）才能原地改名；例如 tv.danmaku.bil2"
            } else {
                "包名不合法：须 15 个字符、每段字母开头（当前 ${s.coexistPackage.length} 个字符）"
            }
        }
        val info = s.info
        infoView.text = when {
            s.selectedName == null -> "未选择 APK"
            info == null -> "已选择：${s.selectedName}\n校验未完成"
            else -> buildString {
                append("已选择：").append(s.selectedName).append('\n')
                append("包名：").append(info.packageName.ifEmpty { "?" }).append('\n')
                append("构建：").append(info.versionName.ifEmpty { "?" })
                    .append(" (").append(info.versionCode).append(")").append('\n')
                append("大小：")
                    .append(String.format(Locale.US, "%.1f MB", info.sizeBytes / 1048576.0))
                    .append('\n')
                append("签名：").append(
                    when {
                        info.signatureDigest == null -> "读不到"
                        info.signatureMatches -> "官方证书"
                        else -> "非官方（${info.signatureDigest.take(12)}…）"
                    }
                ).append('\n')
                append("结论：").append(if (info.ok) "可打包" else "不能打包")
            }
        }
        statusView.text = s.status
        // 校验阶段：形状扭动 LoadingIndicator；打包阶段：线性波浪进度条（随打包进度起伏推进）
        val verifying = s.busy && !s.packaging
        val packaging = s.busy && s.packaging
        waveView.visibility = if (verifying) View.VISIBLE else View.GONE
        waveView.setRunning(verifying)
        if (verifying) waveView.contentDescription = "正在校验 APK"
        wavyView.visibility = if (packaging) View.VISIBLE else View.GONE
        wavyView.setRunning(packaging)
        if (packaging) {
            wavyView.setProgress(s.progress.coerceAtLeast(0))
            wavyView.contentDescription = "打包进度 ${s.progress.coerceIn(0, 100)}%"
        }
        progressView.text = if (s.progress in 0..100) "进度 ${s.progress}%" else ""
        patchButton.isEnabled = s.canPatch
        patchButton.alpha = if (s.canPatch) 1f else 0.5f
        val idle = !s.busy
        pickButton.isEnabled = idle
        pickButton.alpha = if (idle) 1f else 0.5f
        installButton.visibility = if (idle && s.outputPath != null) View.VISIBLE else View.GONE
    }

    fun close() {
        if (closed) return
        closed = true
        targetMenu.dismiss()
        PatchController.clearListener(listener)
        column.removeAllViews()
        root.removeAllViews()
    }
}
