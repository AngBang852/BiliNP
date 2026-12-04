package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 批次7 E 区第 8 项「自定义同时缓存数」的**装钩层**（上游键 `custom_download_thread`，清单行 251）。
 *
 * 上游是"取代宿主下载设置行的选择器"（数字 1..64 写进宿主行 tag）；7.4.0 实况不一样，
 * 数值由一个**未混淆的独立工具类**管着，故本模块改成两个小而准的锚点（详见 [DownloadThreadPolicy] 文件头）：
 *
 * - site34：`com.bilibili.videodownloader.utils.n#b()`（`public static int`）——宿主读取并发的唯一入口。
 *   开关开且自定义值 > 1 时直接用我们的值；否则原样 `proceed()`（关闭时绝不掺和）。
 * - site35：`tv.danmaku.bili.ui.offline.DownloadingActivity#J9(int)`（`private boolean`，≥2 档的会员门槛）。
 *   开关开时返回 `false`，让宿主 UI、下载服务都按新档位走，不再弹"大会员专享"。
 * - site36：`com.bilibili.videodownloader.manager.i#h(int)`（`public final void`，改线程池大小）。
 *   宿主自己的档位选择器（IPC `0x411`）把池子改小时接管，保证并发数不被缩回 1..3。
 *
 * 值的落盘走宿主自己的写方法 `n.d(int)`（见 [DownloadThreadAction]），避免出现两份互相打架的状态。
 */
internal object DownloadThreadFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点 34：宿主并发读取入口 `n.b()`。（26-33 已被 JsonHook/CopyGuard/LinkOpen/ImageSave/VideoExport 占用） */
    internal const val SITE_GETTER = 34

    /** 站点 35：宿主下载页的会员门槛 `DownloadingActivity.J9(int)Z`。 */
    internal const val SITE_VIP_GATE = 35

    /**
     * 站点 36：宿主改线程池大小 `manager.i#h(int)V`。
     * 只在「宿主想把池子改得比我们小」时接管 —— 见 [DownloadThreadPolicy.guardPoolSize]。
     */
    internal const val SITE_MANAGER = 36

    internal const val SIG_GETTER = "roam.custom_download_thread(n.b getter)"
    internal const val SIG_VIP_GATE = "roam.custom_download_thread(DownloadingActivity.J9 vip gate)"
    internal const val SIG_MANAGER = "roam.custom_download_thread(manager.i.h pool guard)"

    /** 功能开关（本模块自己的键；上游没有键，这是"动作型读取点"的等价物）。 */
    internal fun downloadThreadOn(): Boolean {
        if (Prefs.bool(Prefs.K_ROAM_CUSTOM_DOWNLOAD_THREAD)) return true
        // ★★ 2026-12-04 修：原式是
        //   `DownloadThreadPolicy.storedCount(Prefs.int(key, 0)) > 0`，**恒为 true** ——
        //   `storedCount` 对「未设置/非法」回落 `DEFAULT_COUNT = 1`，而 1 > 0 永远成立。
        //   后果不是"开关失效"，而是**默认就启用**：`shouldBypassVipGate` 恒真，
        //   用户从没设过并发数也会被拆掉大会员下载门槛（违反「装上即无行为变化」）。
        //   现在要求：键必须被显式写过，且值大于宿主默认档位。
        if (!Prefs.contains(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT)) return false
        return DownloadThreadPolicy.storedCount(
            Prefs.int(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT),
        ) > DownloadThreadPolicy.DEFAULT_COUNT
    }

    /** 读配置里的并发数（未设/非法 → 1）。 */
    internal fun storedCount(): Int =
        DownloadThreadPolicy.storedCount(Prefs.int(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT))

    // ------------------------------------------------------------------ 安装

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !downloadThreadOn()) {
            registerBoth(
                // F14 语义统一：开关关闭 = 锚点已知（resolved=true）但未武装（armed=false）。
                resolved = true,
                armed = false,
                reason = "roam master/feature off or roam.custom_download_thread off (gate)",
            )
            return
        }
        val host = runCatching { Class.forName(DownloadThreadPolicy.HOST_CLASS, false, cl) }.getOrNull()
        if (host == null) {
            registerBoth(
                resolved = false,
                armed = false,
                reason = "${DownloadThreadPolicy.HOST_CLASS} not found in host (7.4.0 anchor missing)",
            )
            Logger.w("roam", "custom_download_thread host class missing")
            return
        }
        installGetter(xp, host)
        installVipGate(xp, cl)
        installPoolGuard(xp, cl)
        Logger.i("roam", "custom_download_thread state stored=${storedCount()}")
        Logger.i("roam", HookRegistry.report())
    }

    private fun registerBoth(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE_GETTER, SIG_GETTER, resolved, armed, reason)
        HookRegistry.register(F, SITE_VIP_GATE, SIG_VIP_GATE, resolved, armed, reason)
        HookRegistry.register(F, SITE_MANAGER, SIG_MANAGER, resolved, armed, reason)
    }

    // ------------------------------------------------------------------ site34

    private fun installGetter(xp: XposedInterface, host: Class<*>) {
        val getter = CompatReflect.findMethod(host, DownloadThreadPolicy.HOST_GETTER, 0)
        if (getter == null) {
            HookRegistry.register(
                F, SITE_GETTER, SIG_GETTER, resolved = false, armed = false,
                reason = "${DownloadThreadPolicy.HOST_CLASS}#${DownloadThreadPolicy.HOST_GETTER}() not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(getter)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_GETTER, SIG_GETTER))
                .intercept { chain ->
                    val on = downloadThreadOn()
                    val count = storedCount()
                    // 关闭、或值就是宿主默认 1 时一律放行：装上不动是硬约定（BLOCKER-3）。
                    if (!DownloadThreadPolicy.shouldOverrideHost(on, count)) {
                        chain.proceed()
                    } else {
                        Logger.d(
                            "roam",
                            "download_thread getter override ${DownloadThreadPolicy.describe(on, count, -1, count)}",
                        )
                        chain.proceedWith(count)
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "custom_download_thread getter hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_GETTER, SIG_GETTER, resolved = true, armed = armed,
            reason = if (armed) "n.b() returns roam.download_thread_count (upstream custom_download_thread equivalent)"
            else "hook() rejected by framework",
        )
    }

    // ------------------------------------------------------------------ site35

    private fun installVipGate(xp: XposedInterface, cl: ClassLoader) {
        val activity = runCatching { Class.forName(DownloadThreadPolicy.HOST_ACTIVITY, false, cl) }.getOrNull()
        val gate = activity?.let { cls ->
            runCatching {
                cls.getDeclaredMethod(DownloadThreadPolicy.HOST_VIP_GATE, Int::class.javaPrimitiveType)
                    .also { it.isAccessible = true }
            }.getOrNull()
        }
        if (gate == null) {
            HookRegistry.register(
                F, SITE_VIP_GATE, SIG_VIP_GATE, resolved = false, armed = false,
                reason = "${DownloadThreadPolicy.HOST_ACTIVITY}#${DownloadThreadPolicy.HOST_VIP_GATE}(int) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(gate)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_VIP_GATE, SIG_VIP_GATE))
                .intercept { chain ->
                    val count = storedCount()
                    if (DownloadThreadPolicy.shouldBypassVipGate(downloadThreadOn(), count)) {
                        Logger.d("roam", "download_thread vip gate bypassed for count=$count")
                        chain.proceedWith(false)
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "custom_download_thread vip gate hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_VIP_GATE, SIG_VIP_GATE, resolved = true, armed = armed,
            reason = if (armed) "DownloadingActivity.J9(int) no longer requires vip while option on"
            else "hook() rejected by framework",
        )
    }

    // ------------------------------------------------------------------ site36

    /**
     * 站点 36：`manager.i#h(int)` 守卫。
     *
     * 为什么必须补这一处（子代理审计结论）：宿主下载页那个 BottomSheet 选完档位后走
     * IPC `0x411` → `VideoDownloadService$d` → `manager/i;->h(I)V`，而 `h(I)` 会按入参
     * `setCorePoolSize` / `setMaximumPoolSize`（`i.smali:2916-2955`，自身不读 prefs）。
     * 只拦 `n.b()` 时，用户点一次宿主选择器就把并发数缩回 1..3。
     *
     * 行为：开启且自定义值 > 宿主入参 → 用我的值 `proceed(newArgs)`；否则原样放行（只往大处改）。
     */
    private fun installPoolGuard(xp: XposedInterface, cl: ClassLoader) {
        val manager = runCatching { Class.forName(DownloadThreadPolicy.HOST_MANAGER_CLASS, false, cl) }.getOrNull()
        val setter = manager?.let { cls ->
            runCatching {
                cls.getDeclaredMethod(DownloadThreadPolicy.HOST_MANAGER_SET, Int::class.javaPrimitiveType)
                    .also { it.isAccessible = true }
            }.getOrNull()
        }
        if (setter == null) {
            HookRegistry.register(
                F, SITE_MANAGER, SIG_MANAGER, resolved = false, armed = false,
                reason = "${DownloadThreadPolicy.HOST_MANAGER_CLASS}#${DownloadThreadPolicy.HOST_MANAGER_SET}(int) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(setter)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_MANAGER, SIG_MANAGER))
                .intercept { chain ->
                    val incoming = (chain.args.getOrNull(0) as? Int) ?: -1
                    val want = DownloadThreadPolicy.guardPoolSize(
                        enabled = downloadThreadOn(),
                        stored = Prefs.int(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT),
                        incoming = incoming,
                    )
                    if (want == null) {
                        chain.proceed()
                    } else {
                        Logger.d("roam", "download_thread pool guard host=$incoming -> $want")
                        chain.proceed(arrayOf<Any?>(want))
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "custom_download_thread pool guard hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_MANAGER, SIG_MANAGER, resolved = true, armed = armed,
            reason = if (armed) "manager.i.h(int) cannot shrink the pool below roam.download_thread_count"
            else "hook() rejected by framework",
        )
    }
}
