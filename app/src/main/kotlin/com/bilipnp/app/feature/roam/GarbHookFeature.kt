package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import org.json.JSONObject
import java.io.File

/**
 * **直接接管宿主「取当前装扮」的所有出口**（2026-11-08，第二轮）。
 *
 * 上一轮只钩了 `g#I`，日志证明钩子装上了（`armed=true`）但**没有一次 override 生效**
 * （没有任何 `garb overridden` 行）—— 说明宿主渲染走的不是那一个入口。
 *
 * 这次按 dex 把所有返回 `Garb` 的方法全钩上：
 * ```
 * tv.danmaku.bili.ui.garb.core.g#I(Context,Z) / J / L / M / N
 * tv.danmaku.bili.ui.garb.j#H()      ← 当前生效装扮的内存快照
 * tv.danmaku.bili.ui.garb.j#f(Context)
 * ```
 * 只要有自定义主题就返回我们构造的 `Garb`，谁问都给同一份。
 *
 * 另外：日志统一用 `roam` 这个 tag（`roam.garb_hook` 不在明文白名单里，会被脱敏成
 * `<redacted len=N>`，前几轮因此看不到任何有用信息）。
 */
internal object GarbHookFeature {

    /** 必须用白名单里的 tag，否则日志被脱敏。 */
    private const val TAG = "roam"
    private const val F = "roam.garb_hook"
    private const val SITE = 146

    private const val GARB_CLASS = "com.bilibili.lib.ui.garb.Garb"
    private const val CORE = "tv.danmaku.bili.ui.garb.core.g"
    private const val STORE = "tv.danmaku.bili.ui.garb.j"
    private const val FASTJSON = "com.alibaba.fastjson.JSON"

    @Volatile private var garbCls: Class<*>? = null
    @Volatile private var parseMethod: java.lang.reflect.Method? = null

    /** 缓存上次构造结果，避免每次取装扮都解析 JSON。 */
    @Volatile private var cachedKey: String = ""
    @Volatile private var cached: Any? = null
    /** 早退缓存键（配置代次 + 开关 + 主题商店状态），命中就不再解析任何 JSON。 */
    @Volatile private var cachedEarlyKey: String = ""

    /**
     * 零分配快路径判据（2026-12-14 第二轮）。
     *
     * 真机稳态数据：`GarbManager#getCurGarb` / `getGarbWithNightMode` 每 10 秒各被调
     * ~200 次，我们自己每次仍要花 0.4~0.6ms。原早退路径每次都要读 3 个 Prefs 键 +
     * **拼一段 `"g<gen>#true#false"` 字符串**再比较 —— 在每帧路径上就是纯浪费。
     *
     * 现在：所有会改变结果的写入口（[Prefs.write] / [Prefs.applyBatch] /
     * [Prefs.applyImportedPrefs]）都会 `bumpGeneration()`，所以**只看代次**即可判定
     * 缓存是否有效。命中时成本 = 2 次 volatile 读。
     */
    @Volatile private var fastGen: Long = Long.MIN_VALUE

    /** 上次在该代次下判定为「没有自定义主题」（直接返回 null，不解析）。 */
    @Volatile private var fastNull: Boolean = false

    fun install(xp: IHookBridge, cl: ClassLoader) {
        garbCls = runCatching { Class.forName(GARB_CLASS, false, cl) }.getOrNull()
        val jsonCls = runCatching { Class.forName(FASTJSON, false, cl) }.getOrNull()
        if (garbCls == null || jsonCls == null) {
            Logger.w(TAG, "garb_hook: class missing garb=" + (garbCls != null) + " json=" + (jsonCls != null))
            return
        }
        parseMethod = runCatching {
            jsonCls.getMethod("parseObject", String::class.java, Class::class.java)
        }.getOrNull()
        if (parseMethod == null) {
            Logger.w(TAG, "garb_hook: fastjson parseObject not found")
            return
        }

        var armed = 0
        armed += hookClass(xp, cl, CORE)
        armed += hookClass(xp, cl, STORE)
        // ★ 2026-12-06：9.21 取装扮汇聚点迁到 `com.bilibili.lib.ui.garb.GarbManager`。
        //   旧 `ui.garb.core.g` / `ui.garb.j` 已消失（9.21 classes30 反编译确认），
        //   不补这条 = 应用主题后宿主仍读服务端 Garb，界面看起来「没生效/被还原」。
        armed += hookGarbManager(xp, cl)
        // ★ 2026-11-08：**改写「设置当前装扮」的入参**。
        //   只钩读取不够 —— 日志显示 override ok 一直返回我们的对象，但界面还是复原，
        //   说明宿主在启动后用 j#F(Garb,ZZZ) 把服务端下发的 Garb 又写进了内存/文件。
        //   钩住这些 setter，把第 0 个参数（Garb）换成我们的，之后谁读都是我们的。
        armed += hookSetters(xp, cl)
        // ★ 2026-11-08 再补：宿主的换肤广播接收器 `j$h#onReceive` 会从 Intent 里取
        //   `key_garb_data` 直接应用 —— 那是绕过 setter 的另一条路。把 extra 换掉。
        armed += hookReceiver(xp, cl)
        // ★ 2026-11-08 终极防线：`GarbWatcher.onChanged(Garb)` 是所有观察者（界面）拿装扮的
        //   唯一分发点。前面 setter/receiver 都拦了还闪，说明还有别的调用方；
        //   这里把分发的对象直接换掉，UI 收到的永远是我们的。
        armed += hookWatcher(xp, cl)
        Logger.i(TAG, "garb_hook: armed=$armed (core+store+manager+setters+receiver+watcher)")
    }

    /** 钩 `GarbWatcher.onChanged(Garb)`：把分发给界面的 Garb 换掉。 */
    private fun hookWatcher(xp: IHookBridge, cl: ClassLoader): Int {
        val cls = runCatching {
            Class.forName("com.bilibili.lib.ui.garb.GarbWatcher", false, cl)
        }.getOrNull() ?: return 0
        val target = garbCls ?: return 0
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "onChanged" && it.parameterCount == 1 && it.parameterTypes[0] == target
            }
        }.getOrNull() ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE + 3, "watcher#onChanged"))
                .intercept { chain ->
                    val mine = runCatching { override(Prefs.appContext) }.getOrNull()
                    if (mine != null) {
                        Logger.i(TAG, "garb_hook: watcher replaced")
                        chain.proceed(arrayOf<Any?>(mine))
                    } else {
                        chain.proceed()
                    }
                }
        }.isSuccess
        return if (ok) 1 else 0
    }

    /** 钩换肤广播接收器：把 Intent 里的 `key_garb_data` 换成我们那份。 */
    private fun hookReceiver(xp: IHookBridge, cl: ClassLoader): Int {
        val cls = runCatching {
            Class.forName("tv.danmaku.bili.ui.garb.j\$h", false, cl)
        }.getOrNull() ?: return 0
        val m = runCatching {
            cls.getDeclaredMethod(
                "onReceive", Context::class.java, android.content.Intent::class.java,
            )
        }.getOrNull() ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE + 2, "receiver#onReceive"))
                .intercept { chain ->
                    runCatching {
                        val intent = chain.getArg(1) as? android.content.Intent
                        val raw = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
                        if (intent != null && raw.isNotBlank() && Prefs.bool(Prefs.K_ROAM_SKIN)) {
                            intent.putExtra("key_garb_data", raw)
                            Logger.i(TAG, "garb_hook: receiver extra replaced")
                        }
                    }
                    chain.proceed()
                }
        }.isSuccess
        return if (ok) 1 else 0
    }

    /** 钩「设置当前装扮」的方法：把入参 Garb 换掉。 */
    private fun hookSetters(xp: IHookBridge, cl: ClassLoader): Int {
        val store = runCatching { Class.forName(STORE, false, cl) }.getOrNull() ?: return 0
        val target = garbCls ?: return 0
        var n = 0
        for (m in runCatching { store.declaredMethods }.getOrDefault(emptyArray())) {
            if (m.parameterCount == 0) continue
            if (m.parameterTypes[0] != target) continue
            if (m.returnType != Void.TYPE) continue
            val sig = "setter#" + m.name + "/" + m.parameterCount
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 1, sig))
                    .intercept { chain ->
                        val mine = runCatching { override(Prefs.appContext) }.getOrNull()
                        if (mine != null) {
                            // Chain 没有 setArg；要改用 `proceed(Object[])` 传入替换后的实参。
                            val args = (chain.args ?: emptyList<Any?>()).toMutableList()
                            if (args.isNotEmpty()) args[0] = mine
                            Logger.i(TAG, "garb_hook: setter arg replaced " + m.name)
                            chain.proceed(args.toTypedArray())
                        } else {
                            chain.proceed()
                        }
                    }
            }.isSuccess
            if (ok) n++
        }
        return n
    }

    /** 钩一个类里所有返回 Garb 的方法。 */
    private fun hookClass(xp: IHookBridge, cl: ClassLoader, className: String): Int {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return 0
        val target = runCatching { Class.forName(GARB_CLASS, false, cl) }.getOrNull() ?: return 0
        var n = 0
        for (m in runCatching { cls.declaredMethods }.getOrDefault(emptyArray())) {
            if (m.returnType != target) continue
            val sig = className + "#" + m.name + "/" + m.parameterCount
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, sig))
                    .intercept { chain ->
                        val original = chain.proceed()
                        val ctx = firstContext(chain.args)
                        val replaced = runCatching { override(ctx) }.getOrNull()
                        replaced ?: original
                    }
            }.isSuccess
            if (ok) n++
        }
        return n
    }

    /**
     * 9.21：钩 `com.bilibili.lib.ui.garb.GarbManager` 里所有**静态**、返回 `Garb` 的方法
     * （`getCurGarb()` / `getGarbWithNightMode(Context)` / …）。
     *
     * 9.21 把取装扮的入口从 `tv.danmaku.bili.ui.garb.core.g` / `j` 迁到了
     * `com.bilibili.lib.ui.garb.GarbManager`；旧钩点全部 MISS 时界面仍读服务端 Garb，
     * 表现就是「应用主题后过一会儿又还原」。
     */
    private fun hookGarbManager(xp: IHookBridge, cl: ClassLoader): Int {
        val cls = runCatching {
            Class.forName("com.bilibili.lib.ui.garb.GarbManager", false, cl)
        }.getOrNull() ?: return 0
        val target = garbCls ?: return 0
        var n = 0
        for (m in runCatching { cls.declaredMethods }.getOrDefault(emptyArray())) {
            if (m.returnType != target) continue
            if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
            val sig = "GarbManager#" + m.name + "/" + m.parameterCount
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 4, sig))
                    .intercept { chain ->
                        val original = chain.proceed()
                        val ctx = firstContext(chain.args)
                        val replaced = runCatching { override(ctx) }.getOrNull()
                        replaced ?: original
                    }
            }.isSuccess
            if (ok) n++
        }
        return n
    }

    /** 从参数里找 Context（有的方法只有 `()`）。 */
    private fun firstContext(args: List<Any?>?): Context? {
        args?.forEach { if (it is Context) return it }
        return Prefs.appContext
    }

    /**
     * 有自定义主题就返回宿主 Garb 对象。
     *
     * 数据来源优先级（2026-11-08 真机教训）：
     * 1. `roam.theme_garb` —— **我们自己存的那份**。宿主会用自己的数据覆盖磁盘上的
     *    `garb.conf`（日志里出现过 `nameLen=0`，就是被覆盖后读到的），所以不能只信文件；
     * 2. 磁盘 `files/garb/<mid>/garb.conf` —— 兜底（例如用户手动放了文件）。
     */
    /**
     * 「主题商店」页面是否在前台（2026-11-09）。
     *
     * 用户报「主题色页…原来的颜色不显示颜色」：那个页面的调色板读的是**当前 Garb 的颜色**，
     * 而我们整份替换了 Garb（经常是别人做的主题，颜色字段和官方对不上），
     * 于是调色板全部变空/同色。
     *
     * 结论：**打开主题商店时让宿主用自己的 Garb**，页面恢复正常；离开后继续用我们的。
     */
    @Volatile private var themeStoreForeground = false

    /** 进入主题商店的时间（`SystemClock.elapsedRealtime()`）。 */
    @Volatile private var themeStoreAt = 0L

    /** 让路最长时长：页面被系统回收/进程没走 onPause 时，不能永久把主题关掉。 */
    private const val STORE_GRACE_MS = 120_000L

    internal fun setThemeStoreForeground(on: Boolean) {
        themeStoreForeground = on
        if (on) themeStoreAt = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * 此刻是否真的要「让路给宿主自己的 Garb」（2026-11-10）。
     *
     * 以前只看布尔：用户在主题商店里被系统杀掉 / 返回时 onPause 没走到，
     * 标志永远停在 true → 之后整份主题都变原版，看起来像「皮肤偶尔失效」。
     * 现在加 2 分钟兜底。
     */
    private fun storeForegroundNow(): Boolean {
        if (!themeStoreForeground) return false
        if (android.os.SystemClock.elapsedRealtime() - themeStoreAt > STORE_GRACE_MS) {
            themeStoreForeground = false
            return false
        }
        return true
    }

    private fun override(ctx: Context?): Any? {
        if (storeForegroundNow()) return null
        // ★★ 2026-12-14 第二轮：零分配快路径（命中 = 1 次 Long 比较 + 最多 1 次 volatile 读）。
        //   ⚠️ 只在 Zygisk 模式启用：那条路上所有配置写入都经过 Prefs.write /
        //   applyBatch / applyImportedPrefs（三处都会 bumpGeneration）。LSPosed 模式的
        //   配置走框架的 RemotePreferences，写入不经过我们的 bump —— 用代次判缓存会
        //   出现「改了开关不生效」，所以那种模式下一律走原来的 key 比较。
        val gen = Prefs.generation
        if (com.bilipnp.app.zygisk.RuntimeEnv.active && gen == fastGen) {
            if (fastNull) return null
            cached?.let { return it }
        }
        val skinOn = Prefs.bool(Prefs.K_ROAM_SKIN)
        val colorOn = GarbColorOverride.active()
        if (!skinOn && !colorOn) {
            fastGen = gen
            fastNull = true
            return null
        }
        // ★ 2026-12-14 性能修复：原来缓存检查在**所有昂贵操作之后** ——
        //   每次都要读 `Prefs.string(theme_garb)`（大字符串）、`GarbColorOverride.apply`
        //   再 `ensureContrast`（各解析一遍 JSON）。真机热点统计：
        //   `GarbManager#getCurGarb` 我们自己 **2.9ms/次 × 167 次**，
        //   `getGarbWithNightMode` 2.2ms × 149 次。
        //   现在把缓存键提到最前面：配置代次 + 两个开关决定一切，命中时零解析直接返回。
        val earlyKey = "g" + gen + "#" + skinOn + "#" + colorOn
        cached?.let { if (earlyKey == cachedEarlyKey) return it }

        val c = ctx ?: Prefs.appContext ?: return null

        val fromPrefs = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
        val base = when {
            fromPrefs.isNotBlank() -> fromPrefs
            else -> {
                val conf = findGarbConf(c) ?: run {
                    Logger.i(TAG, "garb_hook: no garb.conf found")
                    return null
                }
                runCatching { conf.readText() }.getOrNull() ?: return null
            }
        }
        if (base.isBlank()) return null
        // 自定义颜色注入 + 对比度兜底（顶栏/返回按钮不可见的问题由后者兜住）
        val injected = GarbColorOverride.apply(base)
        val raw = GarbColorOverride.ensureContrast(injected).let { text ->
            // ★ 2026-12-06 用户：「应用主题后，底栏文字又不见了」——
            //   宿主的 TabHost 文字色读 `tailColor` / `tailSelectedColor`；旧版
            //   `convertToGarb` 只写了 `tailColor`，`rco2.b()` 判定主题色不完整，
            //   文字回落到默认 `Ga7`（在部分主题下不可见）。这里对**已应用**的
            //   `theme_garb` 做运行时补齐：缺 `tailSelectedColor` 用 `tailColor`，
            //   缺 `tailColor` 用 `tailIconColor`，缺选中色用选中图标色。
            runCatching {
                val o = JSONObject(text)
                if (o.optInt("tailColor", 0) == 0) {
                    o.optInt("tailIconColor", 0).takeIf { it != 0 }?.let { o.put("tailColor", it) }
                }
                if (o.optInt("tailSelectedColor", 0) == 0) {
                    o.optInt("tailIconColorSelected", 0).takeIf { it != 0 }
                        ?.let { o.put("tailSelectedColor", it) }
                        ?: o.optInt("tailColor", 0).takeIf { it != 0 }?.let { o.put("tailSelectedColor", it) }
                }
                o.toString()
            }.getOrDefault(text)
        }

        val key = "c#" + raw.length + "#" + raw.hashCode() + "#" + colorOn
        cached?.let { if (key == cachedKey) return it }

        val cls = garbCls ?: return null
        val m = parseMethod ?: return null
        val obj = runCatching { m.invoke(null, raw, cls) }.getOrNull() ?: run {
            Logger.w(TAG, "garb_hook: parseObject failed len=" + raw.length)
            return null
        }
        val name = runCatching { JSONObject(raw).optString("name", "") }.getOrDefault("")
        cached = obj
        cachedKey = key
        cachedEarlyKey = earlyKey
        fastGen = gen
        fastNull = false
        Logger.i(
            TAG,
            "garb_hook: override ok nameLen=" + name.length +
                " src=" + (if (fromPrefs.isNotBlank()) "prefs" else "file"),
        )
        return obj
    }

    /** 找 `files/garb/<mid>/garb.conf`（多个时取最近修改的）。 */
    private fun findGarbConf(ctx: Context): File? {
        val root = File(ctx.filesDir, "garb")
        val list = runCatching { root.listFiles() }.getOrNull().orEmpty()
        return list.filter { it.isDirectory }
            .map { File(it, "garb.conf") }
            .filter { it.isFile && it.length() > 0 }
            .maxByOrNull { it.lastModified() }
    }
}
