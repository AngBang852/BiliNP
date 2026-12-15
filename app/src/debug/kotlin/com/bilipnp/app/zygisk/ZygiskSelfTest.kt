package com.bilipnp.app.zygisk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.lang.reflect.Method

/**
 * 仅 debug：在模块 App 自己的进程里验证 Zygisk 原生链路（不重启、不刷模块）。
 *
 *   adb shell am broadcast -n com.bilipnp.app/com.bilipnp.app.zygisk.SelfTestReceiver \
 *       -a com.bilipnp.app.SELFTEST
 *   adb logcat -s BiliNPSelfTest
 */
object ZygiskSelfTest {

    @Volatile
    private var loaded = false

    external fun nativeRun(lsplantPath: String): String

    external fun nativeRegisterBridge(): Boolean

    external fun nativeProbeEntryNatives(): String

    external fun nativeHookProbe(target: Method, hooker: Any, callback: Method): Method?

    fun run(context: Context): String {
        if (!loaded) {
            System.loadLibrary("bilipnp_zygisk")
            loaded = true
        }
        // extractNativeLibs=false：.so 没解到 nativeLibraryDir，得走 APK 内路径
        val lsplant = "${context.applicationInfo.sourceDir}!/lib/arm64-v8a/liblsplant.so"
        val report = StringBuilder(nativeRun(lsplant))

        // 端到端验证 Hook：把探针方法挂成返回 42，再从 Kotlin 调一次。
        runCatching {
            val target = SelfTestProbe::class.java.getDeclaredMethod("value")
            val hooker = ProbeHooker()
            val callback = ProbeHooker::class.java.getDeclaredMethod("callback", Array<Any?>::class.java)
            val backup = nativeHookProbe(target, hooker, callback)
            report.append("hook probe backup=").append(backup).append('\n')
            report.append("hook probe value=").append(SelfTestProbe.value()).append('\n')
        }.onFailure { report.append("hook probe threw: ").append(it).append('\n') }

        // 再用真正的 XposedInterface 垫片挂一次（验证 libxposed 类已随 APK 打包、
        // Chain/proceed 语义可用）。
        runCatching {
            report.append("bridge natives=").append(nativeRegisterBridge()).append('\n')
            val shim = ZygiskHookBridge()
            val target = SelfTestProbe::class.java.getDeclaredMethod("value2")
            shim.hook(target)
                .setId("selftest.shim")
                .intercept { chain -> (chain.proceed() as Int) + 100 }
            report.append("shim hook value2=").append(SelfTestProbe.value2()).append('\n')
        }.onFailure { report.append("shim hook threw: ").append(it).append('\n') }

        // 实例方法探针：我的页入口全是实例方法钩子，receiver 位置必须对。
        runCatching {
            val shim = ZygiskHookBridge()
            val target = InstanceProbe::class.java.getDeclaredMethod("ping")
            var seenThis: Any? = null
            shim.hook(target)
                .setId("selftest.instance")
                .intercept { chain ->
                    seenThis = chain.thisObject
                    (chain.proceed() as Int) + 1
                }
            val probe = InstanceProbe()
            val value = probe.ping()
            report.append("instance hook: this=").append(seenThis)
                .append(" expected=").append(probe).append(" value=").append(value).append('\n')
        }.onFailure { report.append("instance hook threw: ").append(it).append('\n') }

        // 复刻 loader 里 ZygiskEntry 的 RegisterNatives，定位 -1 的原因。
        runCatching { report.append(nativeProbeEntryNatives()).append('\n') }
            .onFailure { report.append("entry natives probe threw: ").append(it).append('\n') }
        return report.toString()
    }
}

class InstanceProbe {
    fun ping(): Int = 9
}

object SelfTestProbe {
    @JvmStatic
    fun value(): Int = 7

    @JvmStatic
    fun value2(): Int = 5
}

class ProbeHooker {
    @Suppress("unused")
    fun callback(args: Array<Any?>): Any? = 42
}

class SelfTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = runCatching { ZygiskSelfTest.run(context) }
            .getOrElse { "self-test threw: ${Log.getStackTraceString(it)}" }
        Log.i("BiliNPSelfTest", result)
    }
}