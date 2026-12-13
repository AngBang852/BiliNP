package com.bilipnp.app.feature.roam

/**
 * **当前登录用户 mid**（缓存）。
 *
 * 用于「只替换自己」的判定：空间头图、评论背景、评论挂件都靠它区分自己 / 别人。
 *
 * ## 2026-12-08 关键修复（用户：「评论背景还是原来的，替换没有生效」）
 *
 * 真机日志：
 * ```
 * self_mid err(com.bilibili.lib.accountinfo.BiliAccountInfo)=InvocationTargetException
 * self_mid err(com.bilibili.lib.account.BiliAccountInfo)=ClassNotFoundException
 * ```
 *
 * ⇒ `BiliAccountInfo.get()` 在 9.21 里会抛（账号服务尚未初始化 / 依赖 Hilt 注入），
 * 于是 mid 恒为空，**所有按 mid 判定的功能（评论背景、皮肤编号、挂件）整条静默失效**。
 *
 * 现在首选**宿主自己也在用**的那条路：评论 ViewModel
 * （`comments/viewmodel/l.java`）里写的是
 * ```java
 * mVar.s.set(BiliAccounts.get(this.a).mid() == kVar.e);
 * ```
 * 即 `com.bilibili.lib.accounts.BiliAccounts#get(Context)` → `mid(): long`
 * —— 直接读本地 access token，不需要账号服务初始化，稳定可用。
 * 旧的 `BiliAccountInfo` 路径保留作兜底。
 */
internal object SelfMid {

    @Volatile
    private var loader: ClassLoader? = null

    @Volatile
    private var cache = ""

    @Volatile
    private var probe = 0

    fun install(cl: ClassLoader) {
        loader = cl
    }

    /** 自己的 mid；拿不到返回空串。 */
    fun get(): String {
        if (cache.isNotBlank()) return cache
        readViaBiliAccounts()
        if (cache.isNotBlank()) return cache
        readViaAccountInfo()
        return cache
    }

    /**
     * 预热（`Module.onHostReady` 在 `Prefs.init` 之后调一次）。
     *
     * 见 [readViaBiliAccounts] 的注释：早装阶段 `Prefs.appContext` 还是 null，
     * 首选路径会被跳过；这里让它在 Context 就绪后立刻成功一次，把 mid 缓存住。
     */
    fun prime() {
        get()
    }

    /**
     * 首选：`BiliAccounts.get(ctx).mid()`。
     *
     * ★ 9.21 评论 ViewModel 自己就是这么判"是不是我"的，说明它在任何界面都可用。
     */
    private fun readViaBiliAccounts() {
        // ★ 2026-12-13：原来整段包在 runCatching 里、**没有任何失败日志**，
        //   真机上只看到兜底那三条 err，看不到首选路径为什么不生效。
        //   现在把「ctx 还没就绪」与「调用抛异常」分别记出来（各打前 6 次）。
        val ctx = com.bilipnp.app.core.config.Prefs.appContext
        if (ctx == null) {
            if (probe++ < 6) {
                com.bilipnp.app.core.util.Logger.i("roam", "self_mid via BiliAccounts skipped: appContext=null")
            }
            return
        }
        runCatching {
            val cls = Class.forName(
                "com.bilibili.lib.accounts.BiliAccounts",
                false,
                loader ?: ctx.classLoader,
            )
            val inst = cls.getMethod("get", android.content.Context::class.java)
                .invoke(null, ctx)
            val mid = cls.getMethod("mid").invoke(inst)?.toString().orEmpty()
            if (mid.isNotBlank() && mid != "0") {
                cache = mid
                com.bilipnp.app.core.util.Logger.i("roam", "self_mid via BiliAccounts ok")
            } else if (probe++ < 6) {
                com.bilipnp.app.core.util.Logger.i("roam", "self_mid via BiliAccounts = " + mid)
            }
        }.onFailure {
            if (probe++ < 6) {
                com.bilipnp.app.core.util.Logger.w(
                    "roam",
                    "self_mid via BiliAccounts failed: " + it.javaClass.simpleName + ": " + it.message,
                )
            }
        }
    }

    /** 兜底：`BiliAccountInfo`（9.21 里可能抛 InvocationTargetException，见类注释）。 */
    private fun readViaAccountInfo() {
        for (name in listOf(
            "com.bilibili.lib.accountinfo.BiliAccountInfo",
            "com.bilibili.lib.account.BiliAccountInfo",
            "tv.danmaku.bili.account.BiliAccountInfo",
        )) {
            val step = runCatching {
                val cls = Class.forName(name, false, loader ?: ClassLoader.getSystemClassLoader())
                val inst = cls.getMethod("get").invoke(null)
                val info = cls.getMethod("getAccountInfoFromCache").invoke(inst)
                val mid = info?.javaClass?.getMethod("getMid")?.invoke(info)
                val s = mid?.toString().orEmpty()
                if (s.isNotBlank() && s != "0") cache = s
                "cls=" + name + " mid=" + s
            }.getOrElse { "err(" + name + ")=" + it.javaClass.simpleName }
            if (probe++ < 6) {
                com.bilipnp.app.core.util.Logger.i("roam", "self_mid " + step)
            }
            if (cache.isNotBlank()) return
        }
    }
}
