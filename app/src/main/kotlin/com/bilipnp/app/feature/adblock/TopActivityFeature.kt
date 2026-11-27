package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy

/**
 * 菜单项「隐藏右上角热门活动图标」（参考实现 `Settings.BlockTopActivity` + `MossPatch`）的装钩层。
 *
 * **为什么不能直接钩「数据面」**：上游 `MossPatch` 走的是**响应处理器代理** —— 配套类
 * `app.revanced.bilibili.api.MossResponseHandlerProxy` 说明它替换的是**传给 moss 服务的
 * `MossResponseHandler` 实参**，而不是钩处理器本身。我在宿主 7.4.0 上实测过「直接钩处理器」
 * 这条路走不通：`dxq.py method 'Lcom/bilibili/lib/moss/api/MossResponseHandler;'` 的 6 个方法
 * 全是 `0x401 = PUBLIC|ABSTRACT`（抽象方法，LSPosed 拒挂 —— 与 `PreferenceFragmentCompat`
 * 那次同类问题），且没有共享具体实现可替代（只有零星按调用点生成的匿名类）。
 *
 * 所以照上游路线：钩**服务方法**，把它的 handler 实参换成代理。锚点（`dxq.py method` 实测）：
 * ```
 * Lcom/bapis/bilibili/broadcast/message/main/ResourceMoss;
 *   topActivity(Lcom/google/protobuf/Empty;Lcom/bilibili/lib/moss/api/MossResponseHandler;)V  0x11
 *   unTopActivity()V                                                                          0x11
 * ```
 * `0x11 = PUBLIC|FINAL` ⇒ **具体方法，可挂**。
 *
 * 代理行为：`onNext` 载荷类型是 [TOP_ACTIVITY_REPLY] 就**吞掉**（返回 null，宿主拿不到数据，
 * 图标不渲染）；其余方法原样转发给真 handler。任何一环失败（类/方法找不到、Proxy 建不出）
 * ⇒ 原样 `chain.proceed()`，宁漏勿误杀。
 *
 * 纪律：开关关闭时**不装钩**（`armed=false` 登记），运行期零影响。
 */
internal object TopActivityFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE = 42

    private const val SIG = "adblock.block_top_activity(ResourceMoss#topActivity handler proxy)"

    /** moss 服务客户端（宿主 classes11.dex）。 */
    internal const val MOSS_SERVICE = "com.bapis.bilibili.broadcast.message.main.ResourceMoss"

    /** 要代理的接口。 */
    internal const val MOSS_HANDLER = "com.bilibili.lib.moss.api.MossResponseHandler"

    /** 要吞掉的载荷类型（宿主 classes11.dex）。 */
    internal const val TOP_ACTIVITY_REPLY = "com.bapis.bilibili.broadcast.message.main.TopActivityReply"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ROAM_BLOCK_TOP_ACTIVITY)

    internal fun summary(): String =
        if (Prefs.bool(Prefs.K_ROAM_BLOCK_TOP_ACTIVITY)) {
            "隐藏首页右上角热门活动图标（已开启）"
        } else {
            "隐藏首页右上角热门活动图标"
        }

    /** 纯函数：这条 `onNext` 载荷要不要吞掉（抽出来便于单测）。 */
    internal fun shouldDrop(payloadClassName: String?, on: Boolean): Boolean =
        on && payloadClassName == TOP_ACTIVITY_REPLY

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "roam.block_top_activity=false（开关关闭，未装钩）")
            return
        }
        val hooked = runCatching {
            val serviceCls = Class.forName(MOSS_SERVICE, false, cl)
            val handlerCls = Class.forName(MOSS_HANDLER, false, cl)
            val target = serviceCls.methods.firstOrNull {
                it.name == "topActivity" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            xp.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val delegate = chain.args.getOrNull(1)
                    val proxy = runCatching { proxyHandler(delegate, handlerCls) }.getOrNull()
                    if (proxy == null) {
                        chain.proceed()
                    } else {
                        Logger.i("adblock", "top activity: moss handler proxied (block_top_activity)")
                        chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
                    }
                }
            true
        }.getOrDefault(false)

        if (hooked) {
            register(true, true, "moss handler proxied on $MOSS_SERVICE#topActivity(Empty, MossResponseHandler)")
        } else {
            register(false, false, "$MOSS_SERVICE#topActivity not resolvable on host")
        }
    }

    /** 用 [Proxy] 包一层真 handler：只吞 [TOP_ACTIVITY_REPLY] 的 `onNext`，其余原样转发。 */
    private fun proxyHandler(delegate: Any?, handlerCls: Class<*>): Any? {
        if (delegate == null) return null
        return Proxy.newProxyInstance(
            handlerCls.classLoader ?: TopActivityFeature::class.java.classLoader,
            arrayOf(handlerCls),
        ) { _, method, args ->
            val forward = { method.invoke(delegate, *(args ?: emptyArray())) }
            when {
                method.declaringClass == Any::class.java -> forward()
                method.name == "onNext" && shouldDrop(args?.firstOrNull()?.javaClass?.name, true) -> {
                    Logger.i("adblock", "top activity: reply swallowed (block_top_activity)")
                    null
                }
                else -> runCatching { forward() }.getOrNull()
            }
        }
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String): Boolean =
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
}
