package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.util.Logger
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method

/**
 * 播放器运行时桥：把"当前视频是谁 / 播到哪了 / 怎么跳"从宿主里解析出来。
 *
 * 锚点依据见 `docs/PlayerHook-锚点与实现记录.md`（全部离线验证过）：
 * - 身份：`com.bapis.bilibili.app.playurl.v1.PlayURLMoss.playView(PlayViewReq): PlayViewReply`
 *   （classes12.dex，签名级核验，不依赖 DexKit）
 * - seek：DexKit `usingStrings("[player]seek to")`（classes10.dex 字节扫描命中）
 * - 状态：DexKit `usingStrings("state change, target state")`（同上）
 *
 * 任何一条解析失败都只是"该能力不可用"，逐锚点上报 MISSED，绝不让宿主崩溃。
 */
object PlayerHook {

    const val CLASS_PLAY_URL_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    const val CLASS_PLAY_VIEW_REQ = "com.bapis.bilibili.app.playurl.v1.PlayViewReq"

    const val ANCHOR_IDENTITY = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss.playView"
    const val ANCHOR_SEEK = "[player]seek to"
    const val ANCHOR_STATE = "state change, target state"

    /** 弹幕面（与 `DmPlayerPolicy` 同一套实测锚点；空降的弹幕跳转用）。 */
    const val DM_MOSS = "com.bapis.bilibili.community.service.dm.v1.DMMoss"
    const val DM_SEG_METHOD = "dmSegMobile"
    const val DM_SEG_REQ = "com.bapis.bilibili.community.service.dm.v1.DmSegMobileReq"
    const val DM_GET_ELEMS = "getElemsList"
    const val DM_GET_CONTENT = "getContent"
    const val DM_REQ_GET_CID = "getCid"

    @Volatile
    var seekMethod: Method? = null
        private set

    @Volatile
    var stateMethod: Method? = null
        private set

    @Volatile
    var positionGetter: Method? = null
        private set

    @Volatile
    var durationGetter: Method? = null
        private set

    /**
     * 音量 setter（2026-10-31 新增，给 `mute` 片段用）。
     *
     * 在**同一个** state 宿主类里按名字找：`setVolume` / `setPlayerVolume` / `setMute`。
     * 找不到就不静音（`SponsorFeature` 里会记一行 MISSED），**绝不猜别的类** ——
     * 猜错一个 setter 可能把音量永久钉在 0 或写坏别的参数。
     */
    @Volatile
    var volumeSetter: Method? = null
        private set

    /** 音量 getter（静音前记下原值，出片段恢复用）。 */
    @Volatile
    var volumeGetter: Method? = null
        private set

    /**
     * 最近一次 tick 拿到的播放器实例（**弱引用**）。
     *
     * 给「播放器底部按钮」用：点「开始标记」时需要**当场**读播放位置，
     * 而 tick 里的位置是上一次状态回调的值（可能差几百毫秒）。
     * 用 WeakReference 避免模块攒住播放器导致泄漏。
     */
    private var lastPlayerRef: java.lang.ref.WeakReference<Any>? = null

    var lastPlayer: Any?
        get() = lastPlayerRef?.get()
        set(value) {
            lastPlayerRef = value?.let { java.lang.ref.WeakReference(it) }
        }

    /** 解析是否已完成（无论成败）。 */
    @Volatile
    var resolved: Boolean = false
        private set

    /**
     * 后台解析播放器方法。DexKit 查询必须离开主线程（§3.2.3）；
     * 32 位进程已在 DexWarmUp 内降配 threads=2 / concurrentQueries=1。
     */
    fun resolveAsync(cl: ClassLoader, onDone: () -> Unit = {}) {
        Thread({
            try {
                doResolve(cl)
            } catch (t: Throwable) {
                Logger.w("sponsor", "player resolve failed: ${t.javaClass.simpleName}")
            } finally {
                resolved = true
                onDone()
            }
        }, "bilipnp-player").apply { isDaemon = true }.start()
    }

    private fun doResolve(cl: ClassLoader) {
        // 2026-12-21：等 DexKit 预热完成（warmUp 是异步的），最多 8s。
        DexWarmUp.awaitReady(8000L)
        val bridge = DexWarmUp.bridgeOrNull() ?: run {
            Logger.w("sponsor", "dexkit bridge unavailable, player anchors unresolved")
            return
        }

        // seek：方法体内含 "[player]seek to" 日志串
        seekMethod = runCatching {
            bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create().usingStrings(ANCHOR_SEEK)))
                .firstOrNull()?.getMethodInstance(cl)
        }.getOrNull()
        seekMethod?.let {
            it.isAccessible = true
            Logger.d("sponsor", "seek resolved class=${it.declaringClass.name} params=${it.parameterTypes.joinToString()}")
        } ?: Logger.w("sponsor", "seek MISSED: no method contains the anchor string")

        // 状态：同串定位所在类，再在类内挑 long 型无参 getter（字段/方法名混淆，按签名挑）
        stateMethod = runCatching {
            bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create().usingStrings(ANCHOR_STATE)))
                .firstOrNull()?.getMethodInstance(cl)
        }.getOrNull()
        val host = stateMethod?.declaringClass
        if (host != null) {
            stateMethod!!.isAccessible = true
            // ★ 2026-11-01：7.4.0 的 `r0` **没有** `getCurrentPosition()`（实测 MISSED）。
            //   这里把**所有**无参 long/int 方法都 dump 一遍（只打一次），
            //   用来确定位置到底叫什么名字。
            runCatching {
                val all = host.declaredMethods.filter {
                    it.parameterTypes.isEmpty() &&
                        (it.returnType == Long::class.javaPrimitiveType ||
                            it.returnType == Int::class.javaPrimitiveType ||
                            it.returnType == java.lang.Long::class.java ||
                            it.returnType == java.lang.Integer::class.java)
                }.map { it.name }
                Logger.i("sponsor", "state class no-arg numeric methods(${all.size}): ${all.joinToString(",")}")
            }
            // ★★ 2026-11-01 修：
            //   真机 dump 证明 `r0` 里 **`getCurrentPosition` 是存在的**，
            //   只是它返回 **`int`**，而这里的过滤只认 `long` ⇒ 一开始就被跳过了。
            //   现在 int / long / Integer / Long 四种都收，取值时统一转 Long。
            host.declaredMethods.filter { it.parameterTypes.isEmpty() }.forEach { m ->
                val rt = m.returnType
                val numeric = rt == Long::class.javaPrimitiveType ||
                    rt == Int::class.javaPrimitiveType ||
                    rt == java.lang.Long::class.java ||
                    rt == java.lang.Integer::class.java
                if (!numeric) return@forEach
                val n = m.name
                if (positionGetter == null && (n == "getCurrentPosition" || n == "getPosition")) {
                    positionGetter = m
                } else if (durationGetter == null && (n == "getDuration" || n == "getVideoDuration")) {
                    durationGetter = m
                }
            }
            positionGetter?.isAccessible = true
            durationGetter?.isAccessible = true
            Logger.d("sponsor", "state class=${host.name} pos=${positionGetter?.name} dur=${durationGetter?.name}")
            if (positionGetter == null) {
                Logger.w("sponsor", "position getter MISSED in ${host.name}: mid-video skip may not trigger")
            }

            // 音量：同宿主类里按名字找（见 volumeSetter 的注释：不猜别的类）
            host.declaredMethods.forEach { m ->
                val n = m.name
                val params = m.parameterTypes
                if (volumeSetter == null && params.size == 1 &&
                    (params[0] == Float::class.javaPrimitiveType || params[0] == java.lang.Float::class.java) &&
                    m.returnType == Void.TYPE &&
                    (n == "setVolume" || n == "setPlayerVolume" || n == "setAudioVolume")
                ) {
                    volumeSetter = m
                }
                if (volumeGetter == null && params.isEmpty() &&
                    (m.returnType == Float::class.javaPrimitiveType || m.returnType == java.lang.Float::class.java) &&
                    (n == "getVolume" || n == "getPlayerVolume" || n == "getAudioVolume")
                ) {
                    volumeGetter = m
                }
            }
            volumeSetter?.isAccessible = true
            volumeGetter?.isAccessible = true
            Logger.d("sponsor", "volume set=${volumeSetter?.name} get=${volumeGetter?.name}")
            if (volumeSetter == null) {
                Logger.w("sponsor", "volume setter MISSED in ${host.name}: mute segments will be ignored")
            }
        } else {
            Logger.w("sponsor", "state anchor MISSED")
        }
    }

    /** Theseus2/9.20: exact methods on the same player that owns the media resource. */
    internal fun bindVerifiedPlayer(seek: Method, position: Method, duration: Method, getVolume: Method?, setVolume: Method?) {
        seekMethod = seek.apply { isAccessible = true }
        positionGetter = position.apply { isAccessible = true }
        durationGetter = duration.apply { isAccessible = true }
        volumeGetter = getVolume
        volumeSetter = setVolume
    }

    /** 读取 `PlayViewReq` 的 aid（7.4.0 主要靠这个对身份）；失败返回 0。 */
    fun aidOf(req: Any): Long {
        runCatching {
            val direct = req.javaClass.getMethod("getAid").invoke(req) as? Number
            if (direct != null && direct.toLong() > 0L) return direct.toLong()
        }
        return runCatching {
            val f = req.javaClass.getDeclaredField("aid_").apply { isAccessible = true }
            (f.get(req) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
    }

    /**
     * 读取 `PlayViewReq` 的 bvid。
     *
     * ★★ 2026-11-01 根因修复：**7.4.0 的 `PlayViewReq` 没有 `bvid`，只有 `aid`**
     * （`BvConverter` 的类注释早就写明了：「实例字段为 `aid_ : J` / `cid_ : J`，
     * 无 `bvid_`、无 `getBvid()`」）。
     *
     * ⚠ 用 `aid → BvConverter` 反推**只对旧式 bvid 成立**。B 站 2024 年后的新编码
     * （`BV1rC…` / `BV1y74…`）换不回来，会得到**错误的 bvid**（实测：
     * `BV1rCxe6wEN9 → aid=7113310173 → BV1rC4e1w7N9`）。
     * ⇒ 真正可靠的真 bvid 来自 `ViewMoss.view` 的 `ViewReply.arc.bvid`，
     *   见 `SponsorFeature.installBvidSource`。本方法只作**兜底**。
     */
    fun bvidOf(req: Any): String? {
        // ① 直接有 bvid
        runCatching {
            val direct = req.javaClass.getMethod("getBvid").invoke(req) as? String
            if (!direct.isNullOrBlank()) return direct
        }
        // ② aid → bvid（只对旧式有效，兜底用）
        val aid = aidOf(req)
        if (aid <= 0L) return null
        return com.bilipnp.app.core.util.BvConverter.toBvid(aid)
    }

    /** 读取 `PlayViewReq` 的 cid；失败返回 0。 */
    fun cidOf(req: Any): Long {
        runCatching {
            val direct = req.javaClass.getMethod("getCid").invoke(req) as? Number
            if (direct != null && direct.toLong() > 0L) return direct.toLong()
        }
        // 7.4.0 的字段名是 `cid_`
        return runCatching {
            val f = req.javaClass.getDeclaredField("cid_").apply { isAccessible = true }
            (f.get(req) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
    }

    /** 读取 `PlayViewReply.videoInfo.timelength`（毫秒）；失败返回 0。 */
    fun durationOf(reply: Any): Long = runCatching {
        val info = reply.javaClass.getMethod("getVideoInfo").invoke(reply) ?: return 0L
        (info.javaClass.getMethod("getTimelength").invoke(info) as? Long) ?: 0L
    }.getOrDefault(0L)

    /** 身份链路两个类是否都在宿主里（不加载、只查名）。 */
    fun identityClassesPresent(cl: ClassLoader): Boolean = runCatching {
        Class.forName(CLASS_PLAY_URL_MOSS, false, cl)
        Class.forName(CLASS_PLAY_VIEW_REQ, false, cl)
        true
    }.getOrDefault(false)
}
