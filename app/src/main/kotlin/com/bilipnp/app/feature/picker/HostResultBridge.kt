package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Intent
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.LocalFontPicker
import com.bilipnp.app.ui.nativeui.LocalImagePicker
import io.github.libxposed.api.XposedInterface

/**
 * 宿主进程里的「选图 / 选字体结果回收」（2026-11-06 起，2026-11-07 加固）。
 *
 * ## 为什么必须有它
 *
 * 模块 App（`SettingsActivity`）有自己的 `onActivityResult`，选完图能收到；
 * 但 **宿主内菜单**（`NativeMenuDialog`，跑在 B 站进程）没有我们的 Activity：
 * `LocalImagePicker.request()` 起的 `ACTION_OPEN_DOCUMENT` 结果会回到**宿主 Activity**，
 * 那段代码是 B 站自己的，不会转给我们。
 *
 * ## 两个接收点（2026-11-07 加第二个的原因）
 *
 * | 钩子 | 位置 | 覆盖范围 |
 * |---|---|---|
 * | `Activity#dispatchActivityResult` | 基类私有方法，`ActivityThread` 直接调 | **最可靠**：宿主重写/不调 super 也能收到 |
 * | `Activity#onActivityResult` | 公开回调 | 兜底（老 ROM 没有 dispatch 方法时） |
 *
 * 两者都会把同一个结果送到 [forward]，pickers 内部用 pending 清理做去重：
 * 第二次进入时 pending 已空 ⇒ 立即返回，不重复导入。
 *
 * ## 纪律
 *
 * - 只做转发，**不改宿主返回值、不吞异常**（`chain.proceed()` 的结果原样返回）；
 * - 先让宿主自己走完（after 位置），我们再读结果 —— 不改变宿主行为；
 * - picker 各自按 requestCode 过滤，未知码返回 false，所以全量转发是安全的。
 */
internal object HostResultBridge {

    private const val TAG = "ui"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installDispatchResult(xp, cl)
        installOnActivityResult(xp, cl)
    }

    /** 统一转发：两个 picker 各自按 requestCode 过滤，未知码返回 false。 */
    private fun forward(act: Activity, code: Int, result: Int, data: Intent?) {
        // The host has already received its result. Only a matching live SAF request AND its original
        // Activity can be claimed; duplicate delivery (dispatch + onActivityResult) is ignored.
        if (com.bilipnp.app.ui.nativeui.MenuBackupActions.handleResult(act, code, result, data)) return
        val a = LocalImagePicker.handleResult(act, code, result, data)
        val b = LocalFontPicker.handleResult(act, code, result, data)
        // 2026-11-08：导入自制主题配置也支持选文件
        val c = com.bilipnp.app.feature.picker.ThemeFilePicker
            .handleResult(act, code, result, data)
        // 2026-11-08：启动图 / 启动 Logo 的本地图片选择
        val d = com.bilipnp.app.feature.picker.SplashImagePicker
            .handleResult(act, code, result, data)
        // 2026-11-24：恢复配置的备份文件选择
        val e = com.bilipnp.app.feature.picker.BackupPicker
            .handleResult(act, code, result, data)
        if (a || b || c || d || e) Logger.i(TAG, "host_result: forwarded code=$code result=$result")
    }

    /**
     * `Activity#dispatchActivityResult(String who, int requestCode, int resultCode, Intent data[, String reason])`
     *
     * Android 10 是 4 参、11+ 是 5 参（多一个 reason），所以按「前四个参数类型」匹配，
     * 不写死参数个数。方法不存在（个别 ROM/裁剪框架）只记一行日志，退回到
     * [installOnActivityResult] 那条路。
     */
    private fun installDispatchResult(xp: XposedInterface, cl: ClassLoader) {
        val method = runCatching {
            Class.forName("android.app.Activity", false, cl).declaredMethods.firstOrNull {
                it.name == "dispatchActivityResult" &&
                    it.parameterTypes.size >= 4 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[3] == Intent::class.java
            }
        }.getOrNull()
        if (method == null) {
            Logger.w(TAG, "host_result: dispatchActivityResult 未找到，退回 onActivityResult")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    // 先让宿主自己处理完（onActivityResult → 宿主逻辑），不改变其行为。
                    val out = chain.proceed()
                    runCatching {
                        val act = chain.thisObject as? Activity ?: return@runCatching
                        val code = chain.getArg(1) as? Int ?: return@runCatching
                        val result = chain.getArg(2) as? Int ?: return@runCatching
                        val data = chain.getArg(3) as? Intent
                        forward(act, code, result, data)
                    }
                    out
                }
        }.isSuccess
        Logger.i(TAG, "host_result: dispatch armed=$ok params=${method.parameterCount}")
    }

    /** 公开回调兜底：宿主 Activity 调 `super.onActivityResult` 时到这里。 */
    private fun installOnActivityResult(xp: XposedInterface, cl: ClassLoader) {
        val method = runCatching {
            Class.forName("android.app.Activity", false, cl).getDeclaredMethod(
                "onActivityResult",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Intent::class.java,
            )
        }.getOrNull()
        if (method == null) {
            Logger.w(TAG, "host_result: onActivityResult 未找到，宿主内选图仍不可用")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        val act = chain.thisObject as? Activity ?: return@runCatching
                        val code = chain.getArg(0) as? Int ?: return@runCatching
                        val result = chain.getArg(1) as? Int ?: return@runCatching
                        val data = chain.getArg(2) as? Intent
                        forward(act, code, result, data)
                    }
                    out
                }
        }.isSuccess
        Logger.i(TAG, "host_result armed=$ok (onActivityResult)")
    }
}
