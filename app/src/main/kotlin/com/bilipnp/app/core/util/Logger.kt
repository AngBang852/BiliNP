package com.bilipnp.app.core.util

import android.util.Log
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 双通道日志（技术方案 §3.4）。
 *
 * 安全约束：诊断日志不得写到**公共可写目录**（`/sdcard/Download/...`），
 * 否则明文日志会持续膨胀，内含昵称/文案/photoId，任何持存储权限的
 * 应用都能读走。因此本模块从第一行代码就定死：
 *
 * - **明文通道**：仅允许"可证明非敏感"的内容 —— 类名 / 方法名 / 布尔状态 / 枚举。
 *   tag 白名单 + 净化函数 + **fail-closed**（不在白名单、或超长、或含引号、
 *   或含 ≥15 位连续数字 → 一律降级进密文通道）。
 * - **密文通道**：其余一切（bvid / cid / dynamicId / 文案 / 昵称 / 播放位置）。
 * - **落盘位置**：应用私有目录，**绝不** `/sdcard`。
 * - **大小上限 + 轮转**：防止无上限追加。
 *
 * 禁止 `Runtime.exec("logcat", "-T", "100", "-f", <path>)` 这类外部落盘
 * （这类写法会把敏感日志暴露在公共目录）。
 */
object Logger {

    private const val TAG = "BiliNP"
    private const val MAX_PLAIN_LEN = 8192
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024  // 2 MB
    private const val KEEP_ROTATED = 3

    /**
     * 允许进明文通道的 tag —— 模块**自撰的结构化诊断**。
     *
     * 2026-10-13 修正：原来只有 5 个 tag 在白名单里，导致 `entry` / `sponsor` 等
     * 功能诊断全被降级成 `<redacted len=N sha=...>`，真机排查时**看不到任何有效信息**
     * （实测：入口是否装钩、锚点是否解析全部不可读）。白名单必须覆盖所有功能 tag，
     * 由内容判定（下方四个正则）负责挡真正的敏感数据。
     */
    private val PLAIN_TAGS = setOf(
        "gate", "lifecycle", "resolve", "config", "hook",
        "entry", "sponsor", "quality", "adblock", "roam", "compat", "ui", "unlock", "unlock.proxy", "unlock.parse", "webui",
        // 2026-12-13 锚点解析：tag 不在白名单时整条降级成 `<redacted len=.. sha=..>`，
        // 真机验证看不到 `via=cand0/cache` 与命中类名 —— 而这三项正是适配诊断的核心。
        // 内容侧仍由下方四条正则兜底（锚点日志只有 id/类名/耗时，不含用户数据）。
        "anchor",
        // 2026-12-13 能力矩阵：逐 feature 的 FULL/PARTIAL/NONE 汇总，只含 feature 名与计数。
        "capability",
        // 2026-12-09 视频补帧：不在这里的话 `fx memc` 会被降级成 `<redacted len=.. sha=..>`，
        // 真机上就看不出装没装上、为什么停 —— 这条通道必须能读原文。
        "fx memc",
        // 2026-12-09 视频超分：理由同上，不白名单化会被降级成 <redacted>
        "fx sr",
        // 2026-12-17 版本更新检测：只记「源域名 / 阶段 / 版本号比较」，不含下载链接与用户数据。
        "update",
        // 2026-12-22 音乐播放器：原 android.util.Log.i("BiliNP-Music", …) 直打 logcat，
        // 改走 Logger.d("music", …)（仅调试模式输出；含 bvid/mid 的行仍被下面 ID_FIELD 整条脱敏）。
        "music",
        // 2026-12-26 系统退出历史采集：只记 recorded=N 与失败异常类名，不含 trace 正文。
        "crash",
    )

    /** ≥15 位连续数字：疑似 UID / cid / 手机号 / 时间戳串，禁止明文。 */
    private val LONG_DIGITS = Regex("""\d{15,}""")

    /** ≥32 位连续十六进制：疑似摘要 / 密钥 / access_key / bvid 哈希前缀。 */
    private val LONG_HEX = Regex("""(?i)\b[0-9a-f]{32,}\b""")

    /** 凭据类关键词：命中即降级。 */
    private val SENSITIVE =
        Regex("""(?i)cookie|access_key|refresh_token|authorization|buvid|sessdata|csrf|token""")

    /** URL 查询串：可能夹带 userID 等参数。 */
    private val QUERY = Regex("""[?&][A-Za-z_]+=""")

    /**
     * 标识类字段（2026-11-08 审核 M-2）。
     *
     * 覆盖两类落网之鱼：
     * 1. **裸标识**：`BV1xx411c7mD` / `av170001` / `ep123` / `ss456` —— 12 位
     *    字母数字既不是 15 位数字、也不是 32 位 hex，旧的四条规则全都放行；
     * 2. **KV 形态**：`bvid=…` / `cid=…` / `uid=…` / `url=https://…/space/123456/` ——
     *    值里的数字可能只有 6~10 位（`\d{15,}` 抓不到），路径段里的 uid 更是完全隐形。
     *
     * 命中即**整条降级**（不尝试打码字段）：打码要精确切分 KV，切错一处就漏一段；
     * 而这条通道的代价只是"日志变短"，方向必须选安全的那边。
     */
    private val ID_FIELD = Regex(
        """(?i)\b(?:bv[0-9a-z]{10}|av\d{1,12}|ep\d{1,10}|ss\d{1,10}|""" +
            """\w*(?:bvid|avid|cid|uid|mid|epid|url|uri|title|nick|uname|desc|text|msg|content|path|file|self|u)\s*=\s*\S+)""",
    )

    @Volatile
    private var logDir: File? = null

    /** 当前落盘目录（供「日志」页读取尾部内容；null = 还没初始化）。 */
    val currentDir: File? get() = logDir

    /** 日志文件（还没初始化时返回 null，文件不存在时也返回该 File —— 由调用方判 exists）。 */
    fun currentFile(): File? = logDir?.let { File(it, "bilipnp.log") }

    /**
     * 崩溃日志文件。
     *
     * 与运行日志分开落盘：崩溃时进程可能已经半死，写同一份文件会与异步写线程抢锁，
     * 甚至只写进半行；独立文件 + 同步 append 能保证栈信息完整。
     */
    fun crashFile(): File? = logDir?.let { File(it, "crash.log") }

    /**
     * 记录一条崩溃栈（同步写，不走队列 —— 崩溃时队列线程多半已经不在了）。
     *
     * @return true = 已落盘
     */
    fun appendCrash(text: String): Boolean {
        val dir = logDir ?: return false
        return runCatching {
            dir.mkdirs()
            val f = File(dir, "crash.log")
            // 超过 1MB 就轮转一份 .1，避免无上限增长
            if (f.exists() && f.length() > 1024 * 1024) {
                val old = File(dir, "crash.log.1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            f.appendText(text)
            true
        }.getOrDefault(false)
    }

    @Volatile
    var enabled: Boolean = true
        private set

    /**
     * 总开关（代码级，默认 true）：关掉后连基础日志也不写。
     *
     * 调试设施统一由 [DebugMode.on] 控制（[d] 只在调试模式下输出），
     * [i] / [w] / [e] 基础运行日志不受调试模式影响，照常写。
     */
    fun setEnabled(on: Boolean) {
        enabled = on
    }

    /**
     * 初始化落盘目录。**必须传应用私有目录**（`Context.getFilesDir()`），
     * 不得传 `Environment.getExternalStorageDirectory()`。
     */
    fun init(dir: File) {
        logDir = dir
        dir.mkdirs()
    }

    fun d(tag: String, msg: String) {
        if (!DebugMode.on) return
        write(tag, msg, Log.DEBUG)
    }
    fun i(tag: String, msg: String) = write(tag, msg, Log.INFO)
    fun w(tag: String, msg: String) = write(tag, msg, Log.WARN)
    fun e(tag: String, msg: String, t: Throwable? = null) {
        // 2026-12-30 审核修复（P2-1）：原来只记「异常类名: message」，排查时看不到抛点。
        // 调试模式（maint.debug）下追加前 12 帧栈；release 仍只记一行（控体积、控敏感面）。
        // 栈文本同样过 isPlainSafe：含路径/标识的帧会被整条降级，不会因此漏数据。
        val detail = t?.let { e ->
            val head = "$msg | ${e.javaClass.simpleName}: ${e.message}"
            if (!DebugMode.on) head
            else head + "\n    " + e.stackTrace.take(12).joinToString("\n    ") { it.toString() }
        } ?: msg
        write(tag, detail, Log.ERROR)
    }

    /**
     * 一条待处理的原始日志。
     *
     * ★ 2026-12-30 审核修复（P1-4）：调用线程**只做一次入队**（O(1) 无锁），
     *   净化（5 条正则）、去重、格式化、logcat 输出与写盘全部挪到单个写线程完成。
     *   原实现在调用线程（大量是主线程）跑正则 + `synchronized(recent)` 全局锁 + `Log.println`。
     */
    private class Record(val tag: String, val msg: String, val level: Int, val time: Long)

    private fun write(tag: String, msg: String, level: Int) {
        if (!enabled) return
        offerRecord(Record(tag, msg, level, System.currentTimeMillis()))
    }

    /**
     * 级别 → 单字母（与 Android `Log` 常量一一对应）。
     *
     * 用 `when` 而不是数组下标：`Log.ASSERT=7` 而 `Log.VERBOSE=2`，中间有空位，
     * 数组会有稀疏槽。
     */
    private val LEVEL_CHARS: Map<Int, Char> = mapOf(
        Log.VERBOSE to 'V', Log.DEBUG to 'D', Log.INFO to 'I',
        Log.WARN to 'W', Log.ERROR to 'E', Log.ASSERT to 'A',
    )

    /** 行首时间戳（`yyyy-MM-dd HH:mm:ss.SSS`，与级别字母同一行）。 */
    private val stampFormat = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() =
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    }

    private fun stamp(time: Long): String =
        runCatching { stampFormat.get()!!.format(java.util.Date(time)) }.getOrDefault("--")

    /**
     * fail-closed 判定：只有**明确安全**才返回 true。
     *
     * 纪律（2026-10-13 修正）：白名单只看 tag，**内容判定只看"是不是宿主/用户数据"**，
     * 不再用长度和引号做粗暴拦截 —— 那两条会把模块自己的诊断（含中文 reason、
     * 多行报告）全部打成密文，等于把唯一可用的观测手段关掉。
     *
     * ★ 2026-11-08 审核修复 M-2：上面那条纪律的**漏网之鱼**是「标识类字段」——
     * `bvid=BV1xx411c7mD`、`cid=12345`、`url=https://…/space/123456/` 都既没有
     * 15 位连续数字、也不是 32 位 hex、更不含凭据关键词，于是原文落盘。
     * 这直接推翻了 `SponsorClient` 里「只发哈希前缀、服务端无法反推看什么视频」的
     * 设计声明 —— 请求确实只发了前缀，但**本地日志把完整 bvid 写下来了**。
     * 现在这些字段一律整条降级。
     *
     * 可见性从 private 放宽到 internal 只为让单测能钉住这条策略（`LoggerRedactionTest`）。
     */
    internal fun isPlainSafe(tag: String, msg: String): Boolean {
        if (tag !in PLAIN_TAGS) return false
        if (msg.length > MAX_PLAIN_LEN) return false
        if (LONG_DIGITS.containsMatchIn(msg)) return false
        if (LONG_HEX.containsMatchIn(msg)) return false
        if (SENSITIVE.containsMatchIn(msg)) return false
        if (QUERY.containsMatchIn(msg)) return false
        // 新：标识类字段（视频 / 用户 / 内容 id、URL）。整条降级而不是打码字段 ——
        // 打码要精确切分 KV，任何一处切错就漏一段，而这条通道的代价只是"日志变短"。
        if (ID_FIELD.containsMatchIn(msg)) return false
        return true
    }

    private fun fingerprint(s: String): String =
        Integer.toHexString(s.hashCode())

    /**
     * 异步批量落盘（★ 2026-10-17 流畅度修复）。
     *
     * 事故背景：原实现是 **调用线程同步 `appendText`**，而这个日志的调用点大量在**主线程**
     * （`wire: rect` 每页 20+ 行、`wire: child attached -> rewire` 每挂一个 child 一行、
     * `listener method:` 每个开关行一行 —— 真机实测一页菜单开屏就得写 100~200 行）。
     * 现象就是的「反应流畅度不太行」「页面切换没有动画感」：主线程被文件 I/O
     * （每行一次 `open/write/close` + 一次 `stat` 取 length）拖住，掉帧到动画都看不见。
     *
     * 现在：主线程只做 `queue.offer`（O(1)，无锁），单条后台线程攒批（最多 [MAX_BATCH] 行一次写盘）。
     * 队列满（4096）就**丢新行**：宁可丢诊断，绝不阻塞主线程。
     */
    private val queue = LinkedBlockingQueue<Record>(4096)
    private val writerStarted = AtomicBoolean(false)

    /**
     * 诊断：被丢弃的日志行数（队列打满时 +1），验收时可核对"是否丢过"。
     *
     * ★ 2026-11-08 审核 L-1：原来是 `@Volatile var` + `dropped++` —— 多线程下
     * 读-改-写不是原子的，计数会丢。改成 AtomicLong 后 `dropped` 变成只读视图。
     */
    private val droppedCount = AtomicLong(0)
    val dropped: Long get() = droppedCount.get()

    /** 单批最多处理的条数（写线程内）。 */
    private const val MAX_BATCH = 512

    /** 去重窗口：同一段文本在这个时间窗内只写一次（毫秒）。 */
    private const val DEDUP_WINDOW_MS = 2000L

    /** 去重表上限：超过后清理过期条目。 */
    private const val MAX_RECENT = 256

    /** 被压制计数表上限：超过后强制结算（避免长期繁忙时只增不减）。 */
    private const val MAX_SUPPRESSED = 512

    /**
     * 去重键 = `tag: msg`（**不含时间戳/级别**）。
     *
     * ★ 2026-11-08 审核 M-3：旧实现把整行（含 `HH:mm:ss.SSS`）当键，跨毫秒的同一句话
     * 永远不命中，[DEDUP_WINDOW_MS] 形同虚设。键换成正文后，日志里**不再出现**
     * "同一句刷 1000 次"的假象，被压掉的次数仍由 `(suppressed N duplicate lines)` 补记。
     *
     * ★ 2026-12-30 审核修复（P1-4）：以下三张表**只在写线程访问**，不再需要 `synchronized`。
     *   `suppressed` 原来只在「整整 2 秒没有任何日志」时清空、且从不裁剪 → 繁忙时段只增不减；
     *   现在每条日志处理前按 key 的最近出现时间结算过期补记，并在超过 [MAX_SUPPRESSED] 时强制结算。
     */
    private val recent = LinkedHashMap<String, Long>()

    /** 窗口内被压掉的条数（文本 → 次数）。 */
    private val suppressed = LinkedHashMap<String, Int>()

    private fun offerRecord(r: Record) {
        if (!queue.offer(r)) {
            droppedCount.incrementAndGet()
            return
        }
        if (writerStarted.compareAndSet(false, true)) startWriter()
    }

    private fun startWriter() {
        Thread({
            val batch = ArrayList<Record>(256)
            val out = StringBuilder(16 * 1024)
            while (true) {
                val first = runCatching { queue.take() }.getOrNull() ?: continue
                batch.clear()
                batch.add(first)
                while (batch.size < MAX_BATCH) {
                    val r = queue.poll() ?: break
                    batch.add(r)
                }
                out.setLength(0)
                for (r in batch) process(r, out)
                if (out.isNotEmpty()) writeBatch(out.toString())
            }
        }, "bilipnp-log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /**
     * 写线程内处理一条原始日志：净化 → 格式化 → logcat → 去重 → 追加到本批输出。
     *
     * 去重策略（**去重 + 计数**，不丢信息）：同一段文本在 [DEDUP_WINDOW_MS] 内只落盘一次；
     * 被压掉的条数在窗口结束时补一行 `(suppressed N times)`，所以「发生过多少次」仍然可查。
     */
    private fun process(r: Record, out: StringBuilder) {
        if (!enabled) return
        val plain = isPlainSafe(r.tag, r.msg)
        val body = if (plain) {
            "${r.tag}: ${r.msg}"
        } else {
            // 密文通道：不落原文，只落可核对的指纹 + 长度，便于定位"哪条被降级"。
            "${r.tag}: <redacted len=${r.msg.length} sha=${fingerprint(r.msg)}>"
        }
        // 行格式：`2026-10-29 14:30:22.123 E/BiliNP lifecycle: msg`，日志页按四段解析成卡片。
        val lv: Char = LEVEL_CHARS[r.level] ?: 'I'
        val line = "$lv/" + stamp(r.time) + " " + body
        runCatching { Log.println(r.level, TAG, "[${r.tag}] $body") }

        val now = android.os.SystemClock.elapsedRealtime()
        // 先结算已过期的 suppressed 补记（窗口到期即补，不再依赖“全局静默 2 秒”）。
        flushExpired(now, out, force = suppressed.size >= MAX_SUPPRESSED)

        val prevAt = recent[body]
        if (prevAt != null && now - prevAt < DEDUP_WINDOW_MS) {
            recent[body] = now
            suppressed[body] = (suppressed[body] ?: 0) + 1
            return
        }
        recent[body] = now
        pruneRecent(now)
        out.append(line).append('\n')
    }

    /** 结算 `suppressed` 中窗口已到期（或 [force]）的条目，各补一行 `(suppressed N duplicate lines)`。 */
    private fun flushExpired(now: Long, out: StringBuilder, force: Boolean) {
        if (suppressed.isEmpty()) return
        val it = suppressed.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val last = recent[e.key] ?: 0L
            if (!force && now - last < DEDUP_WINDOW_MS) continue
            // key 是 `tag: msg`，取 tag 段做前缀，别把整句正文重复一遍
            val tag = e.key.substringBefore(':')
            // 补记行必须带 `级别/时间` 前缀，否则日志页正则认不出。
            out.append("I/").append(stamp(System.currentTimeMillis())).append(' ').append(tag)
                .append(": (suppressed ").append(e.value).append(" duplicate lines)\n")
            it.remove()
            recent.remove(e.key)
        }
    }

    /** 顺手清掉过期的 recent 条目，避免表无限长（仍有 suppressed 计数的留给 [flushExpired] 结算）。 */
    private fun pruneRecent(now: Long) {
        if (recent.size <= MAX_RECENT) return
        val it = recent.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value >= DEDUP_WINDOW_MS && !suppressed.containsKey(e.key)) it.remove()
        }
    }

    /** 文件当前长度缓存：避免每行都 `stat`（原实现每行一次 `File.length()`）。只在写线程访问。 */
    private var cachedLen = -1L

    private fun writeBatch(text: String) {
        // 运行日志开关关掉后，连「关闭前已入队、还没落盘」的尾巴也不写 ——
        // 关闭语义是「立刻停」，不是「新日志停了、旧队列继续慢慢写」。
        // 已出队的这批会在本函数返回后丢弃（不再入队，不会在重新打开后补写）。
        if (!enabled) return
        val dir = logDir ?: return
        runCatching {
            val f = File(dir, "bilipnp.log")
            if (cachedLen < 0) cachedLen = if (f.exists()) f.length() else 0
            if (cachedLen > MAX_FILE_BYTES) {
                rotate(f)
                cachedLen = 0
            }
            f.appendText(text)
            // ★ 2026-11-08 审核 L-1：`MAX_FILE_BYTES` 是字节，旧实现累加的是**字符数**；
            //   中文日志按 UTF-8 是 3 字节/字，于是 2 MB 的门限实际要到 ~6 MB 才触发轮转。
            //   每批（≤MAX_BATCH 行）编码一次，开销可忽略。
            cachedLen += text.toByteArray(Charsets.UTF_8).size
        }
    }

    /** 简单轮转：bilipnp.log → .1 → .2 → .3，最旧的丢弃。 */
    private fun rotate(f: File) {
        for (i in KEEP_ROTATED - 1 downTo 1) {
            val src = File(f.parentFile, "${f.name}.$i")
            if (src.exists()) src.renameTo(File(f.parentFile, "${f.name}.${i + 1}"))
        }
        f.renameTo(File(f.parentFile, "${f.name}.1"))
    }

}
