package com.bilipnp.app.zygisk

import android.util.Log
import androidx.annotation.Keep
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * ART hook 运行时（Zygisk 模式）。
 *
 * 与 LSPosed 的差别只在"谁来做 ART 操作"：
 *   - LSPlant 负责方法替换、备份方法生成、参数装箱（native 侧，见 zygisk-native/）
 *   - 这里负责回调排序、Chain 语义、异常模式、逻辑摘钩
 *
 * 关键语义（对齐 libxposed Modern API 102 与 LSPlant 的约定）：
 *  1. LSPlant 的回调签名是 `Object callback(Object[] args)`；
 *     **实例方法/构造器会把 receiver 放在 args[0]，静态方法没有占位**。
 *  2. 同一个 Member 只装一次 LSPlant hook；多个回调在本层排序分发。
 *  3. 摘钩是逻辑摘钩：回调列表空了就直接走备份方法，不物理 unhook
 *     （物理 unhook 会让在途调用的备份方法失效 —— LSPlant 文档明确禁止）。
 *
 * ## 2026-12-14 第二轮精简（见 docs/技术-Zygisk模式交接文档.md §4）
 *
 * 实测修复 8 个业务热点后仍然比 LSPosed 卡 ⇒ 剩下的开销只可能在**每次
 * hook 调用的固定成本**上。这一版把固定成本里能砍的都砍掉，并且把测量口径改成
 * **窗口增量**（原来的 `hits/nanos` 是进程启动以来的累计值，看不出"每秒多少钱"，
 * 一度把 `dispatchTouchEvent 315 次 / 4002ms` 读成"每次 12.7ms"，其实那是整段
 * 累计 —— 这类误读已经踩过两次）。
 *
 * 砍掉的固定成本：
 *  - `args.copyOfRange`：原来每次调用都复制一份参数数组（onDraw/setText 这种每帧
 *    钩子直接变分配热点）。现在 Chain 直接持有原始数组 + receiver 偏移；
 *    `getArgs()` 只有真的被调用时才构造视图（多数拦截器只用 `getArg(0)`）。
 *  - `getArgs()` 原来是 `args.toList()`（每次新建 ArrayList）。
 *  - `Registration.hooker` 原来是 `(Any?) -> Any?` 的 Kotlin 函数对象，每次调用要
 *    穿过一层 lambda + `Any?` 装箱；现在直接持有 `IHookBridge.Hooker`。
 *  - 计时口径：`profiling=false` 时 callback 里**零** nanoTime、零原子操作。
 *    默认只在 debug 包里开（见 [Profiling]）。
 */
@Keep
object ArtHookBridge {

    private const val TAG = "BiliNPZ"

    @JvmStatic
    external fun nativeHookMethod(target: Executable, hooker: Any, callback: Method): Method?

    @JvmStatic
    external fun nativeDeoptimize(target: Executable): Boolean

    @JvmStatic
    external fun nativeAllocateInstance(clazz: Class<*>): Any?

    private val callbackMethod: Method =
        HookEntry::class.java.getDeclaredMethod("callback", Array<Any?>::class.java)

    private val entries = ConcurrentHashMap<Executable, HookEntry>()

    /**
     * 逐 hook 计时开关。
     *
     * 为什么要有开关：`System.nanoTime()` × 2 + 3 个 `AtomicLong.addAndGet` 在
     * 每帧钩子上本身就是几微秒级的净开销，**开着表测出来的"我们自己花了多久"
     * 有一半是表本身**。要看真实数字必须能关。
     *
     * 默认值由 [setProfilingDefault] 控制：debug 包开机默认 true（首次运行时
     * `Module` 会按 `debug.profile` 键覆盖），release 恒为 false。
     */
    @Volatile
    var profiling: Boolean = false
        private set

    fun setProfiling(on: Boolean) {
        profiling = on
        Log.i(TAG, "ArtHookBridge: profiling=$on")
    }

    /** 装一条回调；首次调用时为该 Member 建立 LSPlant hook。 */
    fun hook(
        member: Executable,
        id: String?,
        priority: Int,
        mode: Int,
        hooker: (Any?) -> Any?,
    ): HookEntry.Registration? =
        hookWithHooker(member, id, priority, mode, LambdaHooker(hooker))

    /** 装一条回调（直接收 libxposed 的 Hooker，省掉中间那层 Kotlin lambda）。 */
    fun hookWithHooker(
        member: Executable,
        id: String?,
        priority: Int,
        mode: Int,
        hooker: IHookBridge.Hooker,
    ): HookEntry.Registration? {
        val entry = entries.getOrPut(member) { HookEntry(member) }
        if (!entry.installed) {
            if (!entry.install()) {
                Log.e(TAG, "ArtHookBridge: hook failed for $member")
                return null
            }
        }
        return entry.add(id, priority, mode, hooker)
    }

    fun deoptimize(member: Executable): Boolean = nativeDeoptimize(member)

    fun remove(member: Executable, registration: HookEntry.Registration) {
        entries[member]?.remove(registration)
    }

    fun replace(
        member: Executable,
        registration: HookEntry.Registration,
        hooker: (Any?) -> Any?,
    ) {
        entries[member]?.replaceHooker(registration, LambdaHooker(hooker))
    }

    fun replaceWithHooker(
        member: Executable,
        registration: HookEntry.Registration,
        hooker: IHookBridge.Hooker,
    ) {
        entries[member]?.replaceHooker(registration, hooker)
    }

    /** 兼容旧调用点的适配器（新代码请直接用 [hookWithHooker]）。 */
    private class LambdaHooker(private val fn: (Any?) -> Any?) : IHookBridge.Hooker {
        override fun intercept(chain: IHookBridge.Chain): Any? = fn.invoke(chain)
    }

    /** 每个 Executable 一个实例，LSPlant 把它当作 hooker 对象持有。 */
    @Keep
    class HookEntry(val member: Executable) {

        private val registrations = CopyOnWriteArrayList<Registration>()
        private val installedLatch = CountDownLatch(1)

        /**
         * 排序结果缓存成数组，只在增删改时重建。
         * 原来每次调用都 `sortedByDescending`（分配 List + 排序）—— onDraw/setText
         * 这种每帧钩子上直接变成掉帧元凶。
         */
        @Volatile
        private var ordered: Array<Registration> = emptyArray()

        /** receiver 在 args 里的位置：实例方法 1，静态方法 0。 */
        private val receiverOffset: Int = if (Modifier.isStatic(member.modifiers)) 0 else 1

        @Volatile
        private var backup: Method? = null

        @Volatile
        var installed: Boolean = false
            private set

        // ---- 统计（全部只在 profiling 开时更新）----
        private val hits = AtomicLong(0)
        /** callback 自身总时长（含 backup 时段）。 */
        private val nanos = AtomicLong(0)
        /** 其中"调用原方法"占用的时间；nanos - backupNanos = 我们的净开销。 */
        private val backupNanos = AtomicLong(0)
        /** 单次净开销峰值（抓尖刺：偶发的 GC/锁竞争/首帧初始化会露在这里）。 */
        private val ownPeak = AtomicLong(0)
        /** 回调里抛出的异常次数（PROTECTIVE 吃掉的那些 —— 如果这个数一直涨，
         *  说明某条拦截器每次都在抛，日志里却因为去重看不出来）。 */
        private val errors = AtomicLong(0)

        // ---- 窗口增量（reportWindow 每次刷新）----
        @Volatile private var winHits = 0L
        @Volatile private var winOwn = 0L
        @Volatile private var winPeak = 0L
        @Volatile private var winErrors = 0L

        fun hits(): Long = hits.get()
        fun nanos(): Long = nanos.get()
        fun backupNanos(): Long = backupNanos.get()
        fun ownNanos(): Long = (nanos.get() - backupNanos.get()).coerceAtLeast(0)
        fun errors(): Long = errors.get()

        fun label(): String {
            val base = member.declaringClass.name.substringAfterLast('.') + "#" + member.name
            // ★ 2026-12-14：带上 hook id —— 同一个方法被多个 feature 钩时会打出多行
            //   完全相同的 label（真机见过两个 `n6y1#onBindViewHolder` 各 1.6ms，
            //   却看不出是谁干的）。id 是 `roam.133(roam.home_filter(...))` 这种形式，
            //   这里只留最前 42 个字符，够定位、不刷屏。
            val id = ordered.firstOrNull()?.id ?: return base
            return base + " {" + id.take(42) + "}"
        }

        class Registration(
            val id: String?,
            val priority: Int,
            val mode: Int,
            @Volatile var hooker: IHookBridge.Hooker,
        )

        /**
         * 同一 Member 的首次安装必须串行：hookWithHooker 会在主线程入口装钩与
         * 后台 `bilipnp-deferred` 线程装钩之间并发调用。volatile 的 installed
         * 只能保证可见性，不能阻止两个线程同时进入 nativeHookMethod 重复装钩。
         */
        @Synchronized
        fun install(): Boolean {
            if (installed) return true
            val result = nativeHookMethod(member, this, callbackMethod)
            backup = result
            installed = result != null
            installedLatch.countDown()
            if (result != null) {
                Log.i(TAG, "ArtHookBridge: hooked $member")
            }
            return installed
        }

        private fun rebuildOrdered() {
            ordered = registrations.sortedByDescending { it.priority }.toTypedArray()
        }

        /**
         * 回调列表的读改写同样要串行：removeAll + add 不是原子操作，并发安装
         * 两个回调时可能互相覆盖，导致某个 feature 的 hook 静默丢失。
         */
        @Synchronized
        fun add(id: String?, priority: Int, mode: Int, hooker: IHookBridge.Hooker): Registration {
            // libxposed 语义：同一模块在同一 Member 上，同 id 的新 hook 原子替换旧 hook。
            if (id != null) registrations.removeAll { it.id == id }
            val reg = Registration(id, priority, mode, hooker)
            registrations.add(reg)
            rebuildOrdered()
            return reg
        }

        @Synchronized
        fun remove(reg: Registration) {
            if (registrations.remove(reg)) rebuildOrdered()
        }

        @Synchronized
        fun replaceHooker(reg: Registration, hooker: IHookBridge.Hooker) {
            val index = registrations.indexOf(reg)
            if (index < 0) return
            reg.hooker = hooker      // Registration 内部字段，不用重建数组
        }

        /** LSPlant 的入口：args 含 receiver（实例方法）或不含（静态方法）。 */
        @Keep
        fun callback(rawArgs: Array<Any?>): Any? {
            val prof = profiling
            val t0 = if (prof) System.nanoTime() else 0L
            val b0 = if (prof) backupNanos.get() else 0L
            try {
                val snapshot = ordered
                if (snapshot.isEmpty()) return invokeBackup(rawArgs)
                val receiver = if (receiverOffset == 0) null else rawArgs.getOrNull(0)
                return ChainImpl(this, receiver, rawArgs, receiverOffset, snapshot, 0).proceed()
            } finally {
                if (prof) {
                    val dt = System.nanoTime() - t0
                    hits.incrementAndGet()
                    nanos.addAndGet(dt)
                    // 净开销 = 整次 callback 减掉"调用原方法"占用的部分。
                    notePeak(dt - (backupNanos.get() - b0))
                }
            }
        }

        /** 调用原方法。`rawArgs` 含 receiver（实例方法）/ 不含（静态方法）。 */
        fun invokeBackup(rawArgs: Array<Any?>): Any? {
            val method = backup ?: awaitBackup()
            val prof = profiling
            val t = if (prof) System.nanoTime() else 0L
            try {
                // 2026-12-21：实例方法 0/1/2 参走免拷贝快路径 —— onDraw/setText 这类每帧钩子
                // 原来每次 invokeBackup 都要 copyOfRange 分配一个新数组。
                return when {
                    receiverOffset == 0 -> method.invoke(null, *rawArgs)
                    rawArgs.size == 1 -> method.invoke(rawArgs[0])
                    rawArgs.size == 2 -> method.invoke(rawArgs[0], rawArgs[1])
                    rawArgs.size == 3 -> method.invoke(rawArgs[0], rawArgs[1], rawArgs[2])
                    else -> method.invoke(rawArgs[0], *rawArgs.copyOfRange(1, rawArgs.size))
                }
            } catch (e: java.lang.reflect.InvocationTargetException) {
                // ★★ 2026-12-14 真机事故（`JSON.parseObject` 每次 0.87ms、日志里一堆
                //   `protective hook failed`）：宿主方法自己抛异常（fastjson 解析失败是
                //   常态）时，反射把它包成 InvocationTargetException，我们**原样漏出去**：
                //     ① 宿主的 `catch (JSONException)` 接不到 → 行为悄悄变了；
                //     ② PROTECTIVE 把它当成"拦截器出错"，于是每次打一整条异常栈
                //        （Log.e + getStackTraceString 是 0.5~1ms 级的活）。
                //   正确语义（LSPosed）：`proceed()` 抛**原始**异常；拦截器若不管，
                //   异常原样回到宿主调用点，我们不插嘴。
                val cause = e.targetException ?: e
                lastHost.set(cause)
                throw cause
            } finally {
                if (prof) backupNanos.addAndGet(System.nanoTime() - t)
            }
        }

        /**
         * 最近一次「由宿主方法抛出」的异常对象，用于在上层区分"谁的错"。
         * 必须按线程隔离：多个线程同时调用同一个被 Hook 方法时，共享字段会被
         * 另一个线程的异常覆盖，导致宿主异常被误判成拦截器异常而被吞掉。
         */
        private val lastHost = ThreadLocal<Throwable?>()

        internal fun lastHostThrowable(): Throwable? = lastHost.get()

        private fun awaitBackup(): Method {
            // ART 可能在 nativeHookMethod 返回之前就调用替换方法（真实竞态）。
            if (!installedLatch.await(5, TimeUnit.SECONDS)) {
                throw IllegalStateException("backup method not ready for $member")
            }
            return backup ?: throw IllegalStateException("hook failed for $member")
        }

        internal fun onError() {
            if (profiling) errors.incrementAndGet()
        }

        /** 取走本窗口增量（供 [reportWindow] 调用）。 */
        internal fun drainWindow(): WindowStats {
            val h = hits.get()
            val own = ownNanos()
            val err = errors.get()
            val peak = ownPeak.getAndSet(0)
            val w = WindowStats(
                hits = h - winHits,
                ownNanos = own - winOwn,
                peakNanos = peak,
                errors = err - winErrors,
            )
            winHits = h
            winOwn = own
            winErrors = err
            return w
        }

        class WindowStats(
            val hits: Long,
            val ownNanos: Long,
            val peakNanos: Long,
            val errors: Long,
        )

        internal fun notePeak(ownNs: Long) {
            val cur = ownPeak.get()
            if (ownNs > cur) ownPeak.compareAndSet(cur, ownNs)
        }
    }

    /** libxposed Chain 的实现：proceed 系列语义与 LSPosed 保持一致。 */
    private class ChainImpl(
        private val entry: HookEntry,
        private val receiver: Any?,
        private val raw: Array<Any?>,
        private val off: Int,
        private val registrations: Array<HookEntry.Registration>,
        private val index: Int,
    ) : IHookBridge.Chain {

        /** 去掉 receiver 的参数视图：**用到才建**（多数拦截器只用 getArg(0)）。 */
        private var argView: List<Any?>? = null

        override val executable: Executable get() = entry.member

        override val thisObject: Any? get() = receiver

        override val args: List<Any?>
            get() {
                var v = argView
                if (v == null) {
                    val n = (raw.size - off).coerceAtLeast(0)
                    val list = ArrayList<Any?>(n)
                    for (i in off until raw.size) list.add(raw[i])
                    argView = list
                    v = list
                }
                return v
            }

        override fun getArg(index: Int): Any? = raw[index + off]

        override fun proceed(): Any? = proceedWith(raw)

        override fun proceed(newArgs: Array<Any?>): Any? {
            // libxposed 的 newArgs 不含 receiver；LSPlant 的 backup 需要含 receiver 的数组。
            if (off == 0) return proceedWith(newArgs)
            val arr = arrayOfNulls<Any?>(off + newArgs.size)
            arr[0] = receiver
            System.arraycopy(newArgs, 0, arr, off, newArgs.size)
            return proceedWith(arr)
        }

        override fun proceedWith(result: Any): Any? = result

        override fun proceedWith(result: Any, newArgs: Array<Any?>): Any? = result

        private fun proceedWith(nextRaw: Array<Any?>): Any? {
            if (index >= registrations.size) return entry.invokeBackup(nextRaw)
            val reg = registrations[index]
            val chain = ChainImpl(entry, receiver, nextRaw, off, registrations, index + 1)
            return try {
                reg.hooker.intercept(chain)
            } catch (t: Throwable) {
                // 宿主方法自己抛的异常：原样透传，既不打日志也不做"保护"。
                if (t === entry.lastHostThrowable()) throw t
                // DEFAULT 与 PROTECTIVE 同义（见 IHookBridge.ExceptionMode）：
                // 直接走 ArtHookBridge.hookWithHooker(..., MODE_DEFAULT, ...) 的调用点
                // 也必须得到保护语义，不能让异常穿透宿主。
                if (reg.mode == MODE_PROTECTIVE || reg.mode == MODE_DEFAULT) {
                    entry.onError()
                    Log.e(TAG, "ArtHookBridge: protective hook failed on ${entry.member}", t)
                    defaultValue(entry.member)
                } else {
                    throw t
                }
            }
        }
    }

    const val MODE_DEFAULT = 0
    const val MODE_PROTECTIVE = 1
    const val MODE_PASSTHROUGH = 2

    /**
     * 周期性把「本窗口最热的 hook」打出来（2026-12-14 第二轮）。
     *
     * 口径：**增量**（这 10 秒里花了多少），不是累计。
     * 累计口径会骗人：`dispatchTouchEvent hits=315 total=4002ms` 看上去像每次 12.7ms，
     * 其实是进程启动以来的总和；而稳态时 `GarbManager#getCurGarb` 每 10 秒 200 次、
     * 花 80~98ms —— 一眼就能看出「每帧钩子 0.4ms」这种不能留的数。
     */
    fun reportWindow(limit: Int = 24, windowMs: Long = 10_000L): String {
        val all = entries.values.toList()
        if (all.isEmpty()) return "hooks: none"
        var totalOwn = 0L
        var totalHits = 0L
        var totalErr = 0L
        val rows = all.map { e -> e to e.drainWindow() }
        for ((_, s) in rows) {
            totalOwn += s.ownNanos
            totalHits += s.hits
            totalErr += s.errors
        }
        val pct = if (windowMs > 0) totalOwn * 100.0 / (windowMs * 1_000_000.0) else 0.0
        return buildString {
            append("hooks window: hooks=").append(all.size)
                .append(" calls=").append(totalHits)
                .append(" own=").append(totalOwn / 1_000_000L).append("ms")
                .append(" ownPerSec=").append(totalOwn / windowMs).append("us/s")
                .append(" cpu=").append(String.format("%.2f", pct)).append('%')
                .append(if (totalErr > 0) " errors=$totalErr" else "")
            val hot = rows.filter { it.second.hits > 0 }.sortedByDescending { it.second.ownNanos }.take(limit)
            for ((e, s) in hot) {
                append("\n  ").append(e.label())
                    .append(" n=").append(s.hits)
                    .append(" own=").append(s.ownNanos / 1_000_000L).append("ms")
                    .append(" avg=").append(if (s.hits > 0) s.ownNanos / s.hits / 1000L else 0L).append("us")
                    .append(" peak=").append(s.peakNanos / 1000L).append("us")
                    .append(if (s.errors > 0) " err=" + s.errors else "")
            }
        }
    }

    private val reportStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 启动周期性上报（每 10 秒一次，仅调试模式且 profiling 打开时）。 */
    fun startPeriodicReport() {
        if (!reportStarted.compareAndSet(false, true)) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val task = object : Runnable {
            override fun run() {
                runCatching {
                    if (profiling && com.bilipnp.app.core.util.DebugMode.on) {
                        com.bilipnp.app.core.util.Logger.i("hook", reportWindow())
                    }
                }
                handler.postDelayed(this, 10_000L)
            }
        }
        handler.postDelayed(task, 10_000L)
    }

    private fun defaultValue(member: Executable): Any? {
        val type = (member as? Method)?.returnType ?: return null
        return when (type) {
            Void.TYPE -> null
            java.lang.Boolean.TYPE -> false
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Character.TYPE -> '\u0000'
            else -> null
        }
    }
}
