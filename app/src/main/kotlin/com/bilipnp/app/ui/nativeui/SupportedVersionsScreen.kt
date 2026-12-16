package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.bilipnp.app.core.framework.SupportedVersions

/**
 * 「版本支持」子页（2026-12-15）：
 * 从模块 App 首页 / 模块菜单首页的「查看版本支持」进入，列出三种注入方式
 * （LSPosed / Zygisk / 免 root 打包）各自支持的目标版本，每个版本行尾带「下载」链接；
 * 页面底部列出收录全版本的第三方站点与官方下载中心。
 */
internal class SupportedVersionsScreen(
    private val ctx: Context,
    statusInset: Int = 0,
    private val onClose: () -> Unit,
) {
    private val page = NativeUi.page(ctx, UiTheme.DOCK_HEIGHT + 40)
    private val scroll: ScrollView = page.first
    private val column: LinearLayout = page.second
    private val rows = SettingsRows(ctx)
    private var closed = false
    private val root = FadeHeaderScaffold(
        ctx,
        scroll,
        scroll,
        FeatureOverview.header(
            ctx,
            "版本支持",
            "",
            UiNode.Action("返回", "supported:back", run = { onClose() }),
            sharedActions = false,
        ),
        statusInset,
    )

    init {
        root.setBackgroundColor(UiTheme.sheet(ctx))
        render()
    }

    fun build(): FadeHeaderScaffold = root

    fun close() {
        if (closed) return
        closed = true
        column.removeAllViews()
        root.removeAllViews()
    }

    private fun render() {
        SupportedVersions.groups().forEach { group ->
            val entries = group.entries.map { e ->
                rows.link(
                    key = "supported:${group.key}:${e.versionName}:${e.abi}",
                    symbol = "download",
                    title = e.label,
                    summary = e.detail,
                    tail = "下载",
                    open = { openUrl(e.downloadUrl) },
                )
            }
            if (entries.isNotEmpty()) {
                rows.section(column, group.title, entries)
                column.addView(NativeUi.note(ctx, group.summary))
            }
        }
        val sites = SupportedVersions.sites.map { s ->
            rows.link(
                key = "supported:site:${s.name}",
                symbol = "link",
                title = s.name,
                summary = s.note,
                tail = "打开",
                open = { openUrl(s.url) },
            )
        }
        rows.section(column, "全版本收录站点", sites)
        column.addView(
            NativeUi.note(
                ctx,
                "收录站点为第三方归档，下载后请核对包名 tv.danmaku.bili 与官方签名；下载链接会在浏览器中打开。",
            )
        )
    }

    private fun openUrl(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }.onFailure {
            Toast.makeText(ctx, "打开链接失败：${it.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * 子页覆盖层的进场/退场动画（2026-12-15）：
 * 与 NativePageMotion 的 PUSH/POP 同一手感 —— AOSP 风格淡入 + 32dp 短位移，
 * MIUIX 风格整宽滑入/滑出 + 淡入淡出；关闭动效或系统关闭动画时直接切换。
 */
internal object OverlayTransition {
    private val easing = PathInterpolator(.25f, .08f, .18f, 1f)

    private fun enabled(ctx: Context): Boolean =
        UiPrefs.motionOn() && ValueAnimator.areAnimatorsEnabled()

    private fun travel(ctx: Context, view: View): Float {
        val width = view.width.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        val miuix = StyleOptions.pageMotion(ctx).equals("MIUIX", ignoreCase = true)
        return if (miuix) width.toFloat() else UiTheme.dp(ctx, 32f)
    }

    private fun duration(ctx: Context): Long =
        if (StyleOptions.pageMotion(ctx).equals("MIUIX", ignoreCase = true)) 360L else 220L

    fun enter(view: View) {
        val ctx = view.context
        if (!enabled(ctx)) return
        view.animate().cancel()
        view.alpha = 0f
        view.translationX = travel(ctx, view)
        view.animate()
            .alpha(1f).translationX(0f)
            .setDuration(duration(ctx))
            .setInterpolator(easing)
            .start()
        if (com.bilipnp.app.core.util.DebugMode.on) android.util.Log.i(
            "BiliNP-NativeUI",
            "version overlay phase=enter style=${StyleOptions.pageMotion(ctx)} duration=${duration(ctx)} travel=${travel(ctx, view)}",
        )
    }

    fun exit(view: View, onEnd: () -> Unit) {
        val ctx = view.context
        if (!enabled(ctx)) { onEnd(); return }
        view.animate().cancel()
        view.animate()
            .alpha(0f).translationX(travel(ctx, view))
            .setDuration(duration(ctx))
            .setInterpolator(easing)
            .withEndAction(onEnd)
            .start()
        if (com.bilipnp.app.core.util.DebugMode.on) android.util.Log.i(
            "BiliNP-NativeUI",
            "version overlay phase=exit style=${StyleOptions.pageMotion(ctx)} duration=${duration(ctx)} travel=${travel(ctx, view)}",
        )
    }
}

/**
 * 「版本支持」覆盖层的生命周期：打开/关闭都走 [OverlayTransition]，
 * 关闭动画结束后才移除视图；重复 close 不会重复触发。
 */
internal class VersionSupportOverlay(
    private val ctx: Context,
    private val root: ViewGroup,
    private val statusInset: () -> Int,
) {
    private var container: FrameLayout? = null
    private var screen: SupportedVersionsScreen? = null

    val isOpen: Boolean get() = container != null

    fun open() {
        if (container != null) return
        val s = SupportedVersionsScreen(ctx, statusInset()) { close() }
        val c = FrameLayout(ctx).apply {
            setBackgroundColor(UiTheme.sheet(ctx))
            isClickable = true
            // 底栏 host 带 elevation(3dp)，普通 addView 会被它盖住；子页容器抬高到最上层。
            elevation = NativeUi.px(ctx, 24).toFloat()
            addView(s.build(), FrameLayout.LayoutParams(-1, -1))
        }
        container = c
        screen = s
        root.addView(c, FrameLayout.LayoutParams(-1, -1))
        OverlayTransition.enter(c)
    }

    fun close(): Boolean {
        val c = container ?: return false
        val s = screen
        container = null
        screen = null
        c.animate().cancel()
        OverlayTransition.exit(c) {
            s?.close()
            root.removeView(c)
        }
        return true
    }

    /** 宿主销毁时直接清理，不跑动画。 */
    fun destroy() {
        val c = container ?: return
        container = null
        screen?.close(); screen = null
        c.animate().cancel()
        root.removeView(c)
    }
}
