package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/** 9.21.0 only; install from the main-process entry-only branch, after Prefs.init. */
internal object P2pUpload921 {
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 921
    private val installed = AtomicBoolean(false)
    private val bool = Boolean::class.javaPrimitiveType!!

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        // classes10.dex: IJK pre-init strategy checks and the legacy KMP config provider.
        // 9.26 的 R8 重排：jmt0 → fst0（仍实现 IJKP2PSwitch$Flag，字段 a:IDeviceDecision、get(String,boolean)Z 同形）。
        // 9.25 的 R8 重排：oms0 → jmt0（仍实现 IJKP2PSwitch$Flag，构造器/方法形状一致）；9.21 = qmr0。
        armBooleanGetter(xp, cl, pick(cl, listOf("fst0", "jmt0", "oms0", "qmr0"), "get", bool, false, String::class.java, bool), "get")
        armBooleanGetter(xp, cl, "com.bilibili.ijk.p2p.legacy.DeviceDecisionConfigProvider", "getBoolean")
        // The other IJK OnlineConfigProvider implementations delegate to this exact overload.
        armBooleanGetter(xp, cl, "com.bilibili.lib.dd.DeviceDecision", "getBoolean")

        // classes19.dex: old LIVE Sisters loader. classes15.dex: Android-native Sisters runtime,
        // covering both live permission updates and cached permission replay after initialization.
        armUploadSetter(xp, cl, "com.bilibili.sistersplayer.p2p.SistersPlayerLoader", "setCanP2PUpload", false)
        // 9.26：tvb1 → g5c1（静态字段 a~g、a(boolean)void/b()void/c(Context)void/d()Long 逐项一致）。
        // 9.25：zja1 → tvb1（静态字段 a~g、a/b/c/d 方法签名逐项一致）；9.21 = ig91。
        armUploadSetter(xp, cl, pick(cl, listOf("g5c1", "tvb1", "zja1", "ig91"), "a", Void.TYPE, true, bool), "a", true)
    }

    /** 优先用新版本类名，方法形状对不上时回退旧版本类名。 */
    private fun pick(
        cl: ClassLoader,
        owners: List<String>,
        name: String,
        returns: Class<*>,
        static: Boolean,
        vararg params: Class<*>,
    ): String {
        for (owner in owners) {
            val ok = runCatching {
                isTarget(Class.forName(owner, false, cl).getDeclaredMethod(name, *params), returns, static)
            }.getOrDefault(false)
            if (ok) return owner
        }
        return owners.last()
    }

    private fun enabled() = P2pUpload921Policy.enabled(
        Prefs.bool(Prefs.K_MASTER), Prefs.bool(Prefs.K_FEAT_ROAM), Prefs.bool(Prefs.K_ROAM_DISABLE_P2P_UPLOAD),
    )

    private fun armBooleanGetter(xp: IHookBridge, cl: ClassLoader, owner: String, name: String) {
        arm(xp, cl, owner, name, bool, false, String::class.java, bool) { chain ->
            val key = chain.getArg(0) as? String
            P2pUpload921Policy.ijkOverride(key, P2pUpload921Policy.isIjkUploadKey(key) && enabled())
                ?: chain.proceed()
        }
    }

    private fun armUploadSetter(xp: IHookBridge, cl: ClassLoader, owner: String, name: String, static: Boolean) {
        arm(xp, cl, owner, name, Void.TYPE, static, bool) { chain ->
            val requested = chain.getArg(0) == true
            if (requested && !P2pUpload921Policy.liveUploadAllowed(requested, enabled())) {
                chain.proceed(arrayOf<Any?>(false))
            } else {
                chain.proceed()
            }
        }
    }

    private fun arm(
        xp: IHookBridge,
        cl: ClassLoader,
        owner: String,
        name: String,
        returns: Class<*>,
        static: Boolean,
        vararg params: Class<*>,
        intercept: (IHookBridge.Chain) -> Any?,
    ) {
        val sig = "player921.p2p_upload $owner#$name"
        val resolved = runCatching {
            Class.forName(owner, false, cl).getDeclaredMethod(name, *params).also { method ->
                check(isTarget(method, returns, static)) { "unexpected method shape: $method" }
            }
        }
        val armed = resolved.mapCatching { method ->
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { intercept(it) }
        }
        HookRegistry.register(F, SITE, sig, resolved.isSuccess, armed.isSuccess,
            armed.exceptionOrNull()?.javaClass?.simpleName ?: "9.21 upload only")
        Logger.i("roam", "$sig armed=${armed.isSuccess}")
    }

    private fun isTarget(method: Method, returns: Class<*>, static: Boolean) =
        method.returnType == returns && Modifier.isStatic(method.modifiers) == static &&
            !Modifier.isAbstract(method.modifiers) && !Modifier.isNative(method.modifiers)
}
