package com.bilipnp.app.feature.roam

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「自定义同时缓存数」的**动作层**：设置页点一行 → 数字选择器（1..64）→ 写配置 + 推给宿主。
 *
 * 上游（`biliroaming\C0162h7` case0 + `DialogInterfaceOnClickListenerC0140g7`）是把宿主下载设置行
 * 自带的 1..3 选择器**换成** 1..64 再写回宿主行的 tag；本模块不动宿主 UI（等价收益、零布局风险），
 * 改成自己的动作行，并且**同时**调用宿主写方法 `n.d(int)`，保证"我们看到的"和"宿主用的"是同一个数。
 *
 * 用户可见的效果：非大会员也能把并发调到 2 以上（宿主 `n.b()` 原本硬卡 1，见 [DownloadThreadPolicy]）。
 */
internal object DownloadThreadAction {

    private val main = Handler(Looper.getMainLooper())

    /** 开关当前是否打开（菜单行摘要用）。 */
    fun isOn(): Boolean = DownloadThreadFeature.downloadThreadOn()

    /** 弹数字选择器；在主线程上执行（设置页点击回调未必是主线程）。 */
    fun start(ctx: Context) {
        main.post { showPicker(ctx) }
    }

    private fun showPicker(ctx: Context) {
        val current = DownloadThreadFeature.storedCount()
        runCatching {
            val picker = NumberPicker(ctx).apply {
                minValue = DownloadThreadPolicy.MIN_COUNT
                maxValue = DownloadThreadPolicy.MAX_COUNT
                wrapSelectorWheel = false
                value = DownloadThreadPolicy.clamp(current)
            }
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 24), dp(ctx, 12), dp(ctx, 24), 0)
                addView(
                    TextView(ctx).apply {
                        text = DownloadThreadPolicy.summary(
                            enabled = true,
                            stored = DownloadThreadPolicy.clamp(current),
                        )
                        setTextColor(Color.GRAY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    },
                )
                addView(picker)
            }
            // 主题统一走 core/util/DialogTheme.kt（F19：此前三个文件各抄一份）。
            AlertDialog.Builder(ctx, dialogThemeOf(ctx))
                .setTitle(DownloadThreadPolicy.DIALOG_TITLE)
                .setView(column)
                .setPositiveButton(DownloadThreadPolicy.BUTTON_OK) { _, _ -> apply(ctx, picker.value) }
                .setNegativeButton(DownloadThreadPolicy.BUTTON_CANCEL, null)
                .show()
        }.onFailure {
            Logger.w("roam", "custom_download_thread dialog failed: ${it.javaClass.simpleName}")
            toast(ctx, DownloadThreadPolicy.MSG_FAILED + it.javaClass.simpleName)
        }
    }

    /**
     * 落地：写本模块配置 + 调宿主 `n.d(int)`。返回是否成功推给宿主。
     *
     * 顺序刻意是"先写自己的，再推宿主的"：即使宿主方法拿不到（版本漂移），用户的选择也不会丢，
     * 而 site34 的读取拦截照样能生效 —— 只是宿主的下载页显示不会跟着变。
     */
    fun apply(ctx: Context, count: Int): Boolean {
        val value = DownloadThreadPolicy.clamp(count)
        Prefs.putLocal(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT, value)
        // 2026-11-05：菜单里不再有独立开关，设过数量就等于启用
        Prefs.putLocal(Prefs.K_ROAM_CUSTOM_DOWNLOAD_THREAD, true)
        val hostOk = pushToHost(ctx, value)
        Logger.i("roam", "download_thread apply count=$value hostOk=$hostOk")
        toast(
            ctx,
            if (hostOk) "${DownloadThreadPolicy.MSG_APPLIED}：${DownloadThreadPolicy.label(value)}"
            else DownloadThreadPolicy.MSG_FAILED,
        )
        return hostOk
    }

    /** 调宿主写方法（`public static void n.d(int)`）。方法找不到/调用抛异常都返回 false。 */
    private fun pushToHost(ctx: Context, count: Int): Boolean {
        val cls = runCatching {
            Class.forName(DownloadThreadPolicy.HOST_CLASS, false, ctx.javaClass.classLoader)
        }.getOrNull() ?: return false
        val setter = cls.methods.firstOrNull {
            it.name == DownloadThreadPolicy.HOST_SETTER && it.parameterCount == 1
        } ?: return false
        return runCatching {
            setter.isAccessible = true
            setter.invoke(null, count)
        }.isSuccess
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun toast(ctx: Context, message: String) {
        runCatching { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
            .onFailure { Logger.w("roam", "download_thread toast failed: ${it.javaClass.simpleName}") }
    }
}
