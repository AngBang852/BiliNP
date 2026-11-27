package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.Intent
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「导出视频」（批次7 E 区第 7 项，上游键 `export_video` / 清单行 248）。
 *
 * ## 上游语义（逐行核对哔哩漫游源码）
 * 上游这一项**没有配置键**：`Mg.java` L822 `findPreference("export_video")` 只是挂了个
 * 点击监听；点下去 `F5.java` default 分支把勾选集合塞进静态字段
 * （`Xj.c = ((Xj) this.b).b`）再 `startActivityForResult(Intent.createChooser(
 * ACTION_OPEN_DOCUMENT_TREE, "导出视频"), 4)`；结果在自己的 `Mg.onActivityResult` case 4 里
 * 取出来，按一级目录名在 SAF 目标树里建同名文件夹并递归拷贝。
 *
 * ⇒ 它**完全是设置页自己的能力**（列本机已下载视频 → 勾选 → 选目标目录 → 拷贝），
 * 宿主源码一行都不用改；上游唯一需要"挂钩"的地方就是**收 SAF 结果**——
 * 上游写在它自己的 `PreferenceFragment#onActivityResult` 里。
 *
 * ## 本模块的等价重建（唯一一处装钩）
 * 我们没有上游那段 Fragment 源码，收结果只能钩框架：
 * `android.app.Activity#onActivityResult(int, int, Intent)`（site33），
 * after 语义（先 `proceed()` 再判断）。判据与动作全在
 * [VideoExportPolicy.ownsRequest] / [VideoExportAction.handleResult]：
 *
 * - 请求码必须是 [VideoExportPolicy.PICK_REQUEST]（偏离 2：**不复用上游的 4**，
 *   4 是宿主自己常用短码，撞上就会在别人的回调里干活）；
 * - **并且**必须存在"本次勾选"（[VideoExportAction] 里的待处理集合非空）——
 *   只有用户点过设置页那一行才会有值。两条同时满足才消费这次回调。
 *
 * ⇒ 装上即无行为变化（BLOCKER-3）：不点设置页那一行，这个钩子在宿主里什么都不做。
 *
 * ## 诚实边界
 * - 只覆盖**从 Activity 发起**且经 `Activity#onActivityResult` 回结果的 SAF 流程
 *   （Fragment 的 `onActivityResult` 最终也会汇到 Activity 的这一处，故一并覆盖）；
 * - 宿主若用 `ActivityResultLauncher`/`registerForActivityResult` 走
 *   `androidx.activity.ComponentActivity#onActivityResult` 的新通路，本钩子仍然命中的是
 *   最终汇合点 `Activity#onActivityResult`（7.4.0 的 `ComponentActivity` 仍调用它）；
 * - 未做真机 logcat 验证（与批次7 其余项同一状态）。
 */
internal object VideoExportFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号：site26=JsonHookFeature、27..29=CopyGuardFeature、30..31=LinkOpenFeature、32=ImageSaveFeature。 */
    internal const val SITE = 33

    internal const val SIG = "roam.export_video(Activity.onActivityResult)"

    /** 框架方法名与形参（`android.app.Activity#onActivityResult`）。 */
    internal const val HOST_METHOD = "onActivityResult"

    private val armed = AtomicBoolean(false)

    /** 钩子是否真的挂上了；[VideoExportAction] 在开始流程前用它做前置检查（避免走完流程却收不到结果）。 */
    fun isArmed(): Boolean = armed.get()

    // ------------------------------------------------------------------ 安装

    fun install(xp: XposedInterface, @Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        if (!RoamFeature.enabled()) {
            register(
                // F14 语义统一：开关关闭 = 锚点**已知**（resolved=true）但未武装（armed=false）。
                resolved = true, armed = false,
                reason = "roam master/feature off (gate); export_video has no upstream key, hook is inert until the menu row is used",
            )
            return
        }
        val method = runCatching {
            Activity::class.java.getDeclaredMethod(
                HOST_METHOD,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Intent::class.java,
            )
        }.getOrNull()
        if (method == null) {
            register(
                resolved = false, armed = false,
                reason = "android.app.Activity#onActivityResult(int,int,Intent) not resolvable",
            )
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { dispatch(chain.thisObject, chain.args) }
                        .onFailure {
                            Logger.w(
                                "roam",
                                "export_video dispatch failed: ${it.javaClass.simpleName}: ${it.message}",
                            )
                        }
                    result
                }
            true
        }.getOrElse {
            Logger.w("roam", "export_video hook failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
        armed.set(ok)
        register(
            resolved = true, armed = ok,
            reason = if (ok) {
                "SAF result → ${VideoExportPolicy.CHOOSER_TITLE} copy (request=${VideoExportPolicy.PICK_REQUEST})"
            } else {
                "hook() rejected by framework"
            },
        )
        Logger.i("roam", "export_video armed=$ok request=${VideoExportPolicy.PICK_REQUEST}")
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) =
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)

    // ------------------------------------------------------------------ 结果分发

    /**
     * `onActivityResult(int requestCode, int resultCode, Intent data)` 的三个实参。
     * 非 Int 形参（个别宿主重载过签名）一律当无关请求放行，绝不猜。
     */
    private fun dispatch(thisObject: Any?, args: List<Any?>) {
        val activity = thisObject as? Activity ?: return
        val requestCode = args.getOrNull(0) as? Int ?: return
        val resultCode = args.getOrNull(1) as? Int ?: return
        val data = args.getOrNull(2) as? Intent
        // 2026-10-29：同一个 Activity#onActivityResult 钩子也接「本地背景图片」的结果
        // （菜单是 Dialog，拿不到 onActivityResult，只能借这一处汇合点）。
        if (com.bilipnp.app.ui.nativeui.LocalImagePicker
                .handleResult(activity, requestCode, resultCode, data)
        ) {
            Logger.i("roam", "local_bg handled request=$requestCode result=$resultCode")
            return
        }
        // 2026-10-31：同一条汇合点也接「字幕字体文件」的 SAF 结果。
        if (com.bilipnp.app.ui.nativeui.LocalFontPicker
                .handleResult(activity, requestCode, resultCode, data)
        ) {
            Logger.i("roam", "subtitle_font handled request=$requestCode result=$resultCode")
            return
        }
        if (VideoExportAction.handleResult(activity, requestCode, resultCode, data)) {
            Logger.i("roam", "export_video handled request=$requestCode result=$resultCode")
        }
    }
}
