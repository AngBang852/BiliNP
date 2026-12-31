package com.bilipnp.app.feature.roam

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method

/**
 * 启动图 / 启动 Logo 四项的装钩层（site 54，清单行 225–228）。
 *
 * 四个钩子各自独立、互不依赖：
 *
 * 1. `BrandSplash#getLogoUrl()` → 后置顶替返回值（替换启动 Logo）；
 * 2. `BrandSplash#getThumb()` → 后置顶替返回值（替换启动图）；
 * 3. `BrandSplash#getMode()` → 开关打开时直接返回 `"full"`，**不调 proceed**（强制满屏）；
 * 4. `BrandSplashHelper#j(Context, BrandShowInfo)` → 后置把返回的 Bitmap 重绘成「透明区域填深色」
 *    （深色模式下的背景适配）。
 *
 * 四项全部 fail-soft：类找不到、方法找不到、反射抛异常、Bitmap 尺寸非法，一律回落到宿主原值，
 * 并在 `HookRegistry` 里如实登记原因。这里不做任何网络请求 —— 只改字符串，下载仍由宿主完成。
 */
internal object SplashFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 启动图静图文件名（历史契约，不动）。 */
    const val STILL_FILE = "image.img"

    /** 启动图动图文件名（2026-12-06 新增；与静图同目录）。 */
    const val MOTION_FILE = "image.mp4"

    /** 安装期抓的宿主 Resources（读 uiMode 判夜间模式；不持有 Activity）。 */
    @Volatile
    private var appResources: android.content.res.Resources? = null

    fun enabled(): Boolean = RoamFeature.enabled() && anyOn()

    /**
     * Logo / 启动图：**开关 + URL 二者同时满足才生效**。
     *
     * 之前只有 URL（非空即生效）。加开关后语义变成两道闸：
     * 开关关 ⇒ 即使 URL 还在也不改（保留 URL，便于以后一键开回来）；
     * 开关开但 URL 空 ⇒ 不生效（宿主原样）。
     */
    fun logoOn(): Boolean =
        Prefs.bool(Prefs.K_ROAM_SPLASH_LOGO_ON) &&
            Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL).isNotEmpty()

    fun imageOn(): Boolean =
        Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON) &&
            Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL).isNotEmpty()

    fun forceFullOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SPLASH_FORCE_FULL)

    fun darkBackgroundOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SPLASH_DARK_BG)

    /**
     * 当前启动图是不是**动图**。
     *
     * 三个条件同时满足才算动图：
     * 1. `roam.splash_image_motion` 打开；
     * 2. 替换启动图开关打开（否则宿主原样，动图也不该出现）；
     * 3. `splash/image.mp4` 真的存在且非空 —— 标记可能是旧数据 / 文件被清过，
     *    只有文件在才认，否则静图兜底，绝不让启动页变黑。
     */
    fun motionOn(): Boolean =
        Prefs.bool(Prefs.K_ROAM_SPLASH_MOTION) &&
            Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON) &&
            localExisting(MOTION_FILE)?.length()?.let { it > 0L } == true

    /** 动图（mp4）文件；没有就返回 null。 */
    fun splashVideo(): java.io.File? = localExisting(MOTION_FILE)

    /**
     * 清掉动图状态（换回静图 / 恢复默认 / 重选本地图时调用）。
     *
     * 只关标记不删文件是不够的：下次用户重新打开「应用动图」时，旧 mp4 会被
     * `motionOn()` 当成有效文件直接播 —— 于是「换成静图后又冒出上一张的动图」。
     * 所以标记与文件一起清。
     *
     * @return true = 标记与文件都处理过（文件本来就不在也算成功）
     */
    fun clearMotion(): Boolean {
        val ok = Prefs.putLocal(Prefs.K_ROAM_SPLASH_MOTION, false)
        runCatching { localExisting(MOTION_FILE)?.delete() }
        return ok
    }

    private fun anyOn(): Boolean = forceFullOn() || darkBackgroundOn() || logoOn() || imageOn()


    fun summary(): String = SplashPolicy.describe(
        logoEnabled = logoOn(),
        logoUrl = Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL),
        imageEnabled = imageOn(),
        imageUrl = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL),
        forceFull = forceFullOn(),
        darkBackground = darkBackgroundOn(),
        nightMode = isNightMode(),
    )

    /** 当前是否处于深色模式（取不到当浅色）。 */
    fun isNightMode(): Boolean =
        runCatching {
            // ★ 2026-12-06：早装时 `appResources` 是 null（拿不到 Context）。
            //   优先用运行时已经 init 好的 `Prefs.appContext`，再退系统 Resources。
            val res = appResources
                ?: Prefs.appContext?.resources
                ?: android.content.res.Resources.getSystem()
            (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }.getOrDefault(false)

    /** 幂等守卫：早装（onPackageLoaded）+ 晚装（RoamFeature）只装一次。 */
    @Volatile private var installed = false

    /** 9.21 的位图钩是否挂上（挂上了就由它兼做「深色填充」，7.4 的 helper 钩可退休）。 */
    @Volatile private var bitmap921Armed = false

    fun install(xp: IHookBridge, cl: ClassLoader, appContext: Context?) {
        if (installed) return
        installed = true
        // 2026-11-08 诊断：先确认进入 install、以及开关/键值到底读到什么。
        // （真机出现过「install-enter/leave 都有、但本函数一行日志都没有」的情况，
        //   说明它在 register() 之前就抛了，必须把入口和取值打出来。）
        Logger.i(
            "roam",
            "splash: enter on(image)=" + Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON) +
                " on(logo)=" + Prefs.bool(Prefs.K_ROAM_SPLASH_LOGO_ON) +
                " imgLen=" + Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL).length +
                " logoLen=" + Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL).length,
        )
        appResources = runCatching { appContext?.resources }.getOrNull()

        //   日志实证：`local image src=https://i0.h ok=false dirs=ext=[logo.img] int=[]`。
        //   旧版本把 **http URL** 直接写进这个键（分支里没有 http，返回 null，永远没图）。
        //   这里自愈：发现是 http(s) 就在后台下载到 `splash/image.img`，成功后改写成 `local`。
        runCatching {
            val stored = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
            // 需要修复的两种情况：
            // ① 键里是 http URL（旧版本写进去的）；
            // ② 键是 `local` 但文件不存在（历史版本把图写到了**模块**目录，宿主读不到）。
            // ②的图源从「本地启动图库」里找回第一条 http URL。
            val source = when {
                stored.startsWith("http") -> stored
                stored == "local" && localExisting("image.img") == null -> rememberedSplashUrl()
                else -> null
            }
            if (source != null) {
                Bg.io {
                    val ok = runCatching {
                        // ★ 2026-11-12 关键：**必须写进与读取同一套候选路径**。
                        //   之前用的是 install 传入的 appContext（模块自己的包），
                        //   而读取用的是 `Prefs.appContext`（宿主 tv.danmaku.bili）——
                        //   写到模块目录去了，读的时候 `int=[] ext=[logo.img]` 当然找不到。
                        val target = splashCandidates("image.img").firstOrNull() ?: return@runCatching false
                        target.parentFile?.mkdirs()
                        // ★★ 2026-12-04 修：这里原来用的是 `stored`，而分支 ② 的前提就是
                        //   `stored == "local"` ⇒ `URL("local")` 必抛 MalformedURLException，
                        //   被 runCatching 吞掉后只打一行 "migrate http url failed"。
                        //   也就是说「键是 local 但文件丢失」这种状态**永远修不好**。
                        //   现在用真正算出来的 `source`。
                        val conn = (java.net.URL(source).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 10000
                            readTimeout = 10000
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                            setRequestProperty("Referer", "https://www.bilibili.com/")
                        }
                        try {
                            if (conn.responseCode !in 200..299) return@runCatching false
                            conn.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
                        } finally {
                            conn.disconnect()
                        }
                        target.length() > 0
                    }.getOrDefault(false)
                    if (ok) {
                        Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, "local")
                        Logger.i("roam", "splash: migrated http url -> local image.img")
                    } else {
                        Logger.w("roam", "splash: migrate http url failed")
                    }
                }
            }
        }

        // ★★ 2026-12-06：**早装时不能按开关早退**。
        //   entry-only 宿主（9.21）的启动图钩必须挂在 onPackageLoaded，而那时
        //   `Prefs.init()` 还没跑（拿不到 Context）—— `Prefs.bool` 一律返回默认值 false，
        //   于是这里会直接 `gate off`，表现就是「启动图替换从来没装上」。
        //   现在：Prefs 未就绪时**一律挂上**，四个开关全部在拦截器里逐次现查
        //   （`logoOverride()` / `imageUrlOverride()` / `forceFullOn()` / `darkBackgroundOn()`）。
        //   Prefs 已就绪（晚装路径）时仍保留早退，避免全关状态下白挂 7 个钩。
        if (Prefs.appContext != null && !enabled()) {
            // ★ 2026-11-08：原来这行把 `HookRegistry.report()` 拼进字符串模板，
            //   一旦 report() 抛异常，`Logger.i` 根本不会执行 —— 日志里就出现
            //   「install-enter/leave 都有、但没有任何 splash 行」的怪现象。
            //   日志里不再调用任何可能抛的方法。
            Logger.i("roam", "splash: gate off -> no hooks")
            return
        }

        val splashClass = runCatching { Class.forName(SplashPolicy.BRAND_SPLASH_CLASS, false, cl) }
            .getOrElse { failure ->
                for (sig in SplashPolicy.ALL_SIGS) {
                    register(sig, resolved = false, armed = false, reason = classMissing(failure))
                }
                Logger.w("roam", "splash: ${SplashPolicy.BRAND_SPLASH_CLASS} not found")
                return
            }

        var armed = 0
        // 7.4.x 锚点（9.21 仍在，但显示路径已不走它们；保留做旧宿主兜底）----
        if (armStringGetter(xp, splashClass, SplashPolicy.METHOD_GET_LOGO_URL, SplashPolicy.SIG_LOGO) {
                logoOverride()
            }
        ) armed++
        if (armStringGetter(xp, splashClass, SplashPolicy.METHOD_GET_THUMB, SplashPolicy.SIG_IMAGE) {
                // ★ 2026-12-04：原来这里写死 `true`，等于**绕过** `roam.splash_image_on`
                //   —— 用户关掉开关后只要 URL 还在就会被替换，直到重启宿主。
                SplashPolicy.imageUrlOverride(
                    Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON, false),
                    Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL),
                )
            }
        ) armed++
        if (armMode(xp, splashClass)) armed++

        // 9.21 锚点（2026-12-06 新增）----------------------------------------
        // 9.21 的显示链路是 `BrandShowInfo`，不是 `BrandSplash`：
        //   MainActivityV2#K9 → BrandSplashFragment → BaseBrandSplashFragment#onViewCreated
        //   → `f7l.b(showInfo)` 取 Bitmap、`showInfo.getLogoUrl()` 取 Logo、`getMode()` 判满屏。
        // 因此三件事都要在 BrandShowInfo / f7l 上做，7.4.x 那三个 getter 在 9.21 只影响
        // 设置页预览，不影响真实开屏。
        armed += armShowInfo921(xp, cl)

        if (armDarkBackground(xp, cl)) armed++

        // ★ 2026-11-08：原来这里拼了 `HookRegistry.report()`，它一抛异常整行就不打，
        //   日志里只看到 install-leave 却看不到 armed 数，误判成「没装上」。
        Logger.i("roam", "splash armed $armed/7 imgLen=" + Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL).length +
            " logoLen=" + Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL).length)
        // 2026-11-08：把本地图片能否真正解码也打出来 —— 「选了图但启动页没变」
        // 最常见的原因就是 file:// 指向的文件读不出来。
        runCatching {
            val bmp = localSplashBitmap()
            Logger.i("roam", "splash: local image decodable=" + (bmp != null) +
                (if (bmp != null) " ${bmp.width}x${bmp.height}" else ""))
        }
    }

    /**
     * **9.21 的三个显示钩点**（2026-12-06）。
     *
     * @return 实际挂上的条数（0..3）
     */
    private fun armShowInfo921(xp: IHookBridge, cl: ClassLoader): Int {
        val showInfo = runCatching { Class.forName(SplashPolicy.BRAND_SHOW_INFO_CLASS, false, cl) }
            .getOrNull()
        if (showInfo == null) {
            register(SplashPolicy.SIG_921_LOGO, false, false, "class not found: ${SplashPolicy.BRAND_SHOW_INFO_CLASS}")
            register(SplashPolicy.SIG_921_MODE, false, false, "class not found: ${SplashPolicy.BRAND_SHOW_INFO_CLASS}")
            register(SplashPolicy.SIG_921_BITMAP, false, false, "class not found: ${SplashPolicy.BRAND_SHOW_INFO_CLASS}")
            return 0
        }
        var n = 0

        // ① Logo：`BrandShowInfo#getLogoUrl()` → 我们的地址（BiliImageLoader 支持 file://）
        val logoMethod = findZeroArgString(showInfo, SplashPolicy.METHOD_GET_LOGO_URL)
        if (logoMethod == null) {
            register(SplashPolicy.SIG_921_LOGO, false, false, "method not found: BrandShowInfo#getLogoUrl")
        } else {
            var failure: Throwable? = null
            val ok = runCatching {
                xp.hook(logoMethod)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SplashPolicy.SITE, SplashPolicy.SIG_921_LOGO))
                    .intercept { chain ->
                        val replacement = logoOverride()
                        if (replacement != null) replacement else chain.proceed()
                    }
            }.onFailure { failure = it }.isSuccess
            register(
                SplashPolicy.SIG_921_LOGO, true, ok,
                if (ok) "armed on BrandShowInfo#getLogoUrl" else hookFailed(failure),
            )
            if (ok) n++
        }

        // ② 强制满屏：`BrandShowInfo#getMode()` → "full"
        val modeMethod = findZeroArgString(showInfo, SplashPolicy.METHOD_GET_MODE)
        if (modeMethod == null) {
            register(SplashPolicy.SIG_921_MODE, false, false, "method not found: BrandShowInfo#getMode")
        } else {
            var failure: Throwable? = null
            val ok = runCatching {
                xp.hook(modeMethod)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SplashPolicy.SITE, SplashPolicy.SIG_921_MODE))
                    .intercept { chain ->
                        if (SplashPolicy.forceFullMode(forceFullOn())) SplashPolicy.MODE_FULL
                        else chain.proceed()
                    }
            }.onFailure { failure = it }.isSuccess
            register(
                SplashPolicy.SIG_921_MODE, true, ok,
                if (ok) "armed on BrandShowInfo#getMode (returns ${SplashPolicy.MODE_FULL})" else hookFailed(failure),
            )
            if (ok) n++
        }

        // ③ 启动图：`f7l.b(BrandShowInfo)` 是**唯一**能换图的位置。
        //    宿主自己按 thumbHash 去 ResManager 查文件，查不到就返回 null；
        //    改 `getThumb()` 字符串不会影响这里，所以必须直接顶替返回值。
        val loader = runCatching { Class.forName(SplashPolicy.BITMAP_LOADER_CLASS, false, cl) }.getOrNull()
        val bitmapMethod = loader?.declaredMethods?.firstOrNull {
            it.name == SplashPolicy.METHOD_BITMAP_921 &&
                java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].name.endsWith("BrandShowInfo") &&
                Bitmap::class.java.isAssignableFrom(it.returnType)
        }
        if (bitmapMethod == null) {
            register(
                SplashPolicy.SIG_921_BITMAP, false, false,
                "method not found: ${SplashPolicy.BITMAP_LOADER_CLASS}#${SplashPolicy.METHOD_BITMAP_921}(BrandShowInfo)Bitmap",
            )
        } else {
            var failure: Throwable? = null
            val ok = runCatching {
                xp.hook(bitmapMethod)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SplashPolicy.SITE, SplashPolicy.SIG_921_BITMAP))
                    .intercept { chain ->
                        if (!enabled()) return@intercept chain.proceed()
                        // 预热没启动且图片开关开着：先启动预热；最多等 200ms（本地文件解码通常几十 ms）。
                        if (warmState == WARM_IDLE && imageOn()) warmSplashBitmap()
                        if (warmState == WARM_RUNNING) {
                            runCatching { warmLatch?.await(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        }
                        // 预热进行中/失败时只读缓存，避免在宿主主线程上同步解码或下载。
                        val mine = cachedSplash?.second
                            ?: if (warmState == WARM_OK || warmState == WARM_IDLE) localSplashBitmap() else null
                        if (mine != null) {
                            Logger.i("roam", "splash: serving local bitmap " + mine.width + "x" + mine.height)
                        }
                        val original = chain.proceed()
                        val bitmap = original as? Bitmap
                        val dark = SplashPolicy.darkBackground(darkBackgroundOn(), isNightMode())
                        // ★ 2026-12-20：开关关闭、预热失败、或等待超时还没解出来，一律回落宿主原图，
                        //   绝不让开屏变黑。预热完成后的真图走缓存，不依赖宿主再次调用 loader。
                        when {
                            mine != null && dark -> withDarkBackground(mine)
                            mine != null -> mine
                            bitmap == null || !dark -> original
                            else -> withDarkBackground(bitmap)
                        }
                    }
            }.onFailure { failure = it }.isSuccess
            register(
                SplashPolicy.SIG_921_BITMAP, true, ok,
                if (ok) "armed on ${SplashPolicy.BITMAP_LOADER_CLASS}#b(BrandShowInfo) (local bitmap + dark fill)"
                else hookFailed(failure),
            )
            if (ok) {
                n++
                bitmap921Armed = true
            }
        }
        return n
    }

    /**
     * `getXxx()String` 形态的替换：只有 [override] 非 null 时才顶替返回值。
     * 注意返回值可能是 null（宿主自己的字段就是 null），所以判据是「有没有替换值」而不是「原值空不空」。
     */
    private fun armStringGetter(
        xp: IHookBridge,
        hostClass: Class<*>,
        methodName: String,
        sig: String,
        override: () -> String?,
    ): Boolean {
        val method = findZeroArgString(hostClass, methodName)
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method not found: $methodName")
            return false
        }
        var failure: Throwable? = null
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SplashPolicy.SITE, sig))
                .intercept { chain ->
                    val replacement = override()
                    if (replacement != null) replacement else chain.proceed()
                }
        }.onFailure { failure = it }.isSuccess
        register(
            sig,
            resolved = true,
            armed = ok,
            reason = if (ok) "armed on ${hostClass.simpleName}#$methodName" else hookFailed(failure),
        )
        return ok
    }

    private fun armMode(xp: IHookBridge, hostClass: Class<*>): Boolean {
        val sig = SplashPolicy.SIG_MODE
        val method = findZeroArgString(hostClass, SplashPolicy.METHOD_GET_MODE)
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method not found: getMode")
            return false
        }
        var failure: Throwable? = null
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SplashPolicy.SITE, sig))
                .intercept { chain ->
                    if (SplashPolicy.forceFullMode(forceFullOn())) SplashPolicy.MODE_FULL
                    else chain.proceed()
                }
        }.onFailure { failure = it }.isSuccess
        register(
            sig,
            resolved = true,
            armed = ok,
            reason = if (ok) "armed on ${hostClass.simpleName}#getMode (returns ${SplashPolicy.MODE_FULL})"
            else hookFailed(failure),
        )
        return ok
    }

    private fun armDarkBackground(xp: IHookBridge, cl: ClassLoader): Boolean {
        val sig = SplashPolicy.SIG_DARK
        val helperClass = runCatching { Class.forName(SplashPolicy.HELPER_CLASS, false, cl) }.getOrNull()
        if (helperClass == null) {
            // ★ 2026-12-06：9.21 已删除 `BrandSplashHelper`，深色填充改由
            //   `f7l.b(BrandShowInfo)` 那条钩子完成（同一个拦截器里先换图再填深色）。
            //   这里如实登记成「已被 9.21 钩点取代」，不再报成 MISSED 噪音。
            val covered = bitmap921Armed
            register(
                sig, resolved = false, armed = false,
                reason = if (covered) "superseded by 9.21 hook (f7l.b does image + dark fill)"
                else "class not found: ${SplashPolicy.HELPER_CLASS}",
            )
            return false
        }
        val method = helperClass.declaredMethods.firstOrNull {
            it.name == SplashPolicy.METHOD_HELPER_BITMAP &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == Context::class.java &&
                Bitmap::class.java.isAssignableFrom(it.returnType)
        }
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method not found: ${SplashPolicy.METHOD_HELPER_BITMAP}(Context, BrandShowInfo)")
            return false
        }
        var failure: Throwable? = null
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SplashPolicy.SITE, sig))
                .intercept { chain ->
                    // ★ 2026-11-08 关键（dex 实证）：`j()` 是启动图**真正的加载点**：
                    //   - `showInfo.isDefault()` → decodeResource(宿主自带图)
                    //   - 否则 `d.a(resManager, showInfo.getThumb())` 查本地缓存文件 → decodeFile
                    //   所以只改 `getThumb()` 的字符串**没用** —— 资源管理器查不到就返回 null，
                    //   最终没有图可画。这里直接返回我们自己解码的 Bitmap。
                    val mine = localSplashBitmap()
                    if (mine != null) {
                        Logger.i("roam", "splash: serving local bitmap " + mine.width + "x" + mine.height)
                    }
                    val original = chain.proceed()
                    val bitmap = original as? Bitmap
                    val dark = SplashPolicy.darkBackground(darkBackgroundOn(), isNightMode())
                    when {
                        mine != null && dark -> withDarkBackground(mine)
                        mine != null -> mine
                        bitmap == null || !dark -> original
                        else -> withDarkBackground(bitmap)
                    }
                }
        }.onFailure { failure = it }.isSuccess
        register(
            sig,
            resolved = true,
            armed = ok,
            reason = if (ok) "armed on ${helperClass.simpleName}#j (dark fill in night mode)"
            else hookFailed(failure),
        )
        return ok
    }

    /**
     * 本地启动图/Logo 的候选文件（2026-11-08 v4）。
     * 外置 `getExternalFilesDir` 优先（稳定、adb 可验证），内部 filesDir 兜底。
     */
    private fun splashCandidates(name: String): List<java.io.File> {
        val out = ArrayList<java.io.File>()
        val ctx = Prefs.appContext ?: return out
        runCatching { ctx.getExternalFilesDir(null) }.getOrNull()?.let {
            out.add(java.io.File(java.io.File(it, "splash"), name))
        }
        out.add(java.io.File(java.io.File(ctx.filesDir, "splash"), name))
        return out
    }

    private fun localExisting(name: String): java.io.File? =
        splashCandidates(name).firstOrNull { it.isFile }

    /**
     * Logo 替换值（2026-11-08 v4 存储契约）：
     * `data:image/…` → 原样返回（宿主 Glide 内置 DataUrlLoader）
     * `file://…` → 原样返回
     * 旧哨兵 `local` → 在候选目录里找 logo.img，拼 file://
     * 其它（旧 http(s) URL）→ 照旧走策略
     */
    private fun logoOverride(): String? {
        // ★ 2026-12-04：先判开关 —— 原来这里**完全不看** `roam.splash_logo_on`，
        //   只要 URL 还留着就替换，用户关掉开关后 Logo 仍旧被换，直到重启宿主。
        if (!Prefs.bool(Prefs.K_ROAM_SPLASH_LOGO_ON, false)) return null
        val stored = Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL)
        if (stored.isEmpty()) return null
        if (stored.startsWith("data:image") || stored.startsWith("file://")) return stored
        if (stored == "local") {
            val f = localExisting("logo.img")
            if (f == null) {
                Logger.w("roam", "splash: logo file missing dirs=" + candidateDump())
                return null
            }
            return "file://" + f.absolutePath
        }
        return SplashPolicy.logoUrlOverride(true, stored)
    }

    /** 诊断用：候选目录里实际有什么文件。 */
    private fun candidateDump(): String = runCatching {
        val ctx = Prefs.appContext
        val parts = ArrayList<String>()
        if (ctx != null) {
            runCatching { ctx.getExternalFilesDir(null) }.getOrNull()?.let {
                parts.add("ext=[" + (java.io.File(it, "splash").listFiles()?.joinToString(",") { f -> f.name } ?: "-") + "]")
            }
            val inner = java.io.File(ctx.filesDir, "splash")
            parts.add("int=[" + (inner.listFiles()?.joinToString(",") { f -> f.name } ?: "-") + "]")
        }
        parts.joinToString(" ")
    }.getOrDefault("<ctx null>")

    /** 解码缓存：j() 可能被多次调用，同一配置值只解一次。 */
    @Volatile private var cachedSplash: Pair<String, Bitmap>? = null

    private const val WARM_IDLE = 0
    private const val WARM_RUNNING = 1
    private const val WARM_OK = 2
    private const val WARM_FAILED = 3

    /** 预热状态：未开始 / 进行中 / 成功 / 失败（失败后下次调用可重试）。 */
    @Volatile private var warmState = WARM_IDLE
    @Volatile private var warmLatch: java.util.concurrent.CountDownLatch? = null

    /** 预热：安装时就解一次，避免开屏首帧还在解码（真机「原启动图闪一下」的根因）。 */
    internal fun warmSplashBitmap() {
        if (!enabled() || !imageOn()) return
        if (warmState == WARM_RUNNING || warmState == WARM_OK) return
        val latch = java.util.concurrent.CountDownLatch(1)
        warmLatch = latch
        warmState = WARM_RUNNING
        Thread({
            try {
                val bmp = runCatching { localSplashBitmap() }.getOrNull()
                warmState = if (bmp != null) WARM_OK else WARM_FAILED
                Logger.i("roam", "splash: preloaded bitmap=" + (bmp != null))
            } finally {
                latch.countDown()
            }
        }, "bilipnp-splash-warm").apply { isDaemon = true }.start()
    }

    /**
     * 用户选的本地启动图（2026-11-08 v4 存储契约）：
     * `data:image/…` → base64 解码；`file://…` → 解文件；旧哨兵 `local` → 候选目录找 image.img。
     * 取不到就返回 null，让 `j()` 走宿主原逻辑。
     */
    /**
     * 从「本地启动图库」里取第一条 http URL（自愈用：键是 local 但文件丢了）。
     *
     * 列表结构 `[{url,name,source}]`，也可能是旧格式（纯字符串）。
     */
    private fun rememberedSplashUrl(): String? = runCatching {
        val raw = Prefs.string("roam.splash_images")
        if (raw.isBlank()) return null
        val arr = org.json.JSONArray(raw)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            val u = o?.optString("url") ?: arr.optString(i, "")
            if (u.startsWith("http")) return u
        }
        null
    }.getOrNull()

    private fun localSplashBitmap(): Bitmap? {
        // 开关关 ⇒ 即使 URL 还在也不生效（保留 URL 便于以后一键开回来）。
        if (!imageOn()) return null
        val stored = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
        //   自愈是**异步**的：第一次冷启动时迁移线程还在下载，开屏已经画完了。
        //   这里在取图路径上**同步兜底**：文件不在就当场下载（本方法本来就在后台线程被调用）。
        // ★ 2026-12-06：把「键里是 http URL」也纳入同步兜底 —— 旧版本「本地启动图库 →
        //   应用」直接写了 http URL（真机日志 `src=https://i0.h ok=false`），
        //   那条记录永远解不出图。这里当场下载并改写成 `local`，一次自愈。
        val needFetch = when {
            stored == "local" && localExisting("image.img") == null -> rememberedSplashUrl()
            stored.startsWith("http") -> stored
            else -> null
        }
        if (needFetch != null) {
            runCatching {
                val target = splashCandidates("image.img").firstOrNull() ?: return@runCatching
                target.parentFile?.mkdirs()
                val conn = (java.net.URL(needFetch).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
                    }
                } finally {
                    conn.disconnect()
                }
                if (target.length() > 0) {
                    Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, "local")
                    Logger.i("roam", "splash: sync fetched image.img len=" + target.length())
                }
            }
        }
        // 下载后重新读键（可能刚从 http 改写成 local）
        val now = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
        //   缓存键只有 `stored`（`local` 这个哨兵永远不变），换了新图仍命中旧 Bitmap。
        //   这里把本地文件的 mtime 一起算进键里，换图必定失效。
        val cacheKey = if (now == "local") {
            now + "@" + (localExisting("image.img")?.lastModified() ?: 0L)
        } else {
            now
        }
        cachedSplash?.let { if (it.first == cacheKey) return it.second }
        val bmp = runCatching {
            when {
                now.startsWith("data:image") -> {
                    val b64 = now.substringAfter("base64,", "")
                    if (b64.isEmpty()) null
                    else {
                        val raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(raw, 0, raw.size)
                    }
                }
                now.startsWith("file://") ->
                    BitmapFactory.decodeFile(now.removePrefix("file://"))
                now == "local" ->
                    localExisting("image.img")?.let { BitmapFactory.decodeFile(it.absolutePath) }
                else -> null
            }
        }.getOrNull()
        val src = when {
            now.startsWith("data:") -> "dataUrl(" + now.length + "ch)"
            now.startsWith("file://") -> "file"
            else -> now.take(12)
        }
        Logger.i(
            "roam",
            "splash: local image src=" + src + " ok=" + (bmp != null) +
                (if (bmp != null) " " + bmp.width + "x" + bmp.height else " dirs=" + candidateDump()),
        )
        if (bmp != null) cachedSplash = cacheKey to bmp
        return bmp
    }

    /**
     * 把启动图的**透明区域**填成深色。不含透明像素的图会得到一张视觉相同的副本
     * （刻意如此：宁可无效果，也不去压暗用户的整张启动图）。
     */
    private fun withDarkBackground(source: Bitmap): Bitmap =
        runCatching {
            if (source.width <= 0 || source.height <= 0) return@runCatching source
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(SplashPolicy.DARK_FILL_ARGB)
            canvas.drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            out
        }.getOrDefault(source)

    /** 覆盖层取启动图（公开入口，内部走 localSplashBitmap）。 */
    fun provideSplashBitmap(): Bitmap? = localSplashBitmap()

    /** 覆盖层取 Logo：data URL / file:// 路径 / 旧哨兵 local 都能解。 */
    fun provideLogoBitmap(): Bitmap? = runCatching {
        val stored = Prefs.string(Prefs.K_ROAM_SPLASH_LOGO_URL)
        when {
            stored.startsWith("data:image") -> {
                val b64 = stored.substringAfter("base64,", "")
                if (b64.isEmpty()) null
                else {
                    val raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(raw, 0, raw.size)
                }
            }
            stored.startsWith("file://") -> BitmapFactory.decodeFile(stored.removePrefix("file://"))
            stored == "local" -> localExisting("logo.img")?.let {
                BitmapFactory.decodeFile(it.absolutePath)
            }
            else -> null
        }
    }.getOrNull()

    private fun findZeroArgString(hostClass: Class<*>, name: String): Method? =
        hostClass.declaredMethods.firstOrNull {
            it.name == name && it.parameterCount == 0 && it.returnType == String::class.java
        }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SplashPolicy.SITE, sig, resolved, armed, reason)
    }

    private fun classMissing(failure: Throwable): String =
        "class not found: ${SplashPolicy.BRAND_SPLASH_CLASS} (${failure.javaClass.simpleName})"

    private fun hookFailed(failure: Throwable?): String =
        "hook() failed: ${failure?.javaClass?.simpleName ?: "unknown"}"

    private const val GATE_OFF = "gate: roam master/feature off or splash overrides not configured"
}
