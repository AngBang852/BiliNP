package com.bilipnp.app.feature.sponsor

import java.lang.reflect.Method

/**
 * 「空降助手」的**纯工具层**（2026-12-13 从 `SponsorFeature` 拆出，第三刀）。
 *
 * 只放「无状态、无宿主钩子、可单独测」的反射与解析工具：
 *
 * | 成员 | 用途 |
 * | --- | --- |
 * | [digTitle] / [digTitleDepth] | 递归挖标题（getter → 字段 → 嵌套对象，最多 3 层） |
 * | [digBvid] | 递归挖 bvid（getter → 字段 → 字符串里的 BV 号 → 嵌套对象） |
 * | [toLongSafe] | 反射返回值统一转 Long（int / Integer / long / Long / Number） |
 * | [parseClock] | `mm:ss` / `h:mm:ss` → 毫秒 |
 * | [invokeSeek] | 按宿主 seek 形参逐个适配（**毫秒**，不是秒） |
 * | [BVID_IN_VIEW] / [AID_IN_URI] / [BVID_RE] | BV 号与 aid 的正则 |
 *
 * 拆分边界：**不读任何模块状态**（不碰 `lastBvid` / `controller` / `Prefs`），
 * 因此搬走后原文件里的调用点只需加 `SponsorUtil.` 前缀。
 */
internal object SponsorUtil {

    /** `BV` + 10 位 base58（B 站 bvid 的固定形态）。 */
    internal val BVID_RE = Regex("""BV[1-9A-HJ-NP-Za-km-z]{10}""")

    /** 同一个形态，语义上用于「从 View 文本 / uri 里找 BV 号」。 */
    internal val BVID_IN_VIEW = Regex("""BV[1-9A-HJ-NP-Za-km-z]{10}""")

    /** 从 uri/param 里抽 aid。 */
    internal val AID_IN_URI = Regex("""(?:/video/|aid=|avid=|/av)(\d{4,})""")

    /**
     * 递归挖标题：`getTitle()` / 字段 `title`，最多 3 层。
     *
     * ★ 2026-11-02 真机 dump：列表元素是 `com.bilibili.app.authorspace.util.a`，
     *   里面套 `BiliSpaceVideo`（**字段** `title`/`bvid`，**没有 getter**）
     *   ⇒ 必须递归到嵌套对象、并直接读字段，否则 `titleHit=0`。
     */
    internal fun digTitle(o: Any?): String? = digTitleDepth(o, 0)

    private fun digTitleDepth(o: Any?, depth: Int): String? {
        o ?: return null
        if (depth > 3) return null
        // ① getTitle()
        (runCatching { o.javaClass.getMethod("getTitle").invoke(o) as? String }.getOrNull())
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ② 本层字段 title（含继承来的）
        var cls: Class<*>? = o.javaClass
        while (cls != null) {
            (runCatching {
                cls!!.getDeclaredField("title").apply { isAccessible = true }.get(o) as? String
            }.getOrNull())?.takeIf { it.isNotBlank() }?.let { return it }
            cls = cls.superclass
        }
        // ③ 递归嵌套对象
        var c: Class<*>? = o.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (f.type.isPrimitive || f.type == String::class.java) continue
                if (List::class.java.isAssignableFrom(f.type) ||
                    Map::class.java.isAssignableFrom(f.type)
                ) continue
                val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                digTitleDepth(v, depth + 1)?.let { return it }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 递归挖 bvid：`getBvid()` / 字段 `bvid` / `uri` 里的 `BV…`，最多 3 层。
     */
    internal fun digBvid(o: Any?, depth: Int): String? {
        o ?: return null
        if (depth > 3) return null
        // ① getBvid()
        (runCatching { o.javaClass.getMethod("getBvid").invoke(o) as? String }.getOrNull())
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ② 字段 bvid
        (runCatching {
            o.javaClass.getDeclaredField("bvid").apply { isAccessible = true }.get(o) as? String
        }.getOrNull())?.takeIf { it.isNotBlank() }?.let { return it }
        // ③ 字符串字段里的 BV 号（uri / sharePath 常带）
        for (f in o.javaClass.declaredFields) {
            if (f.type != String::class.java) continue
            val s = runCatching { f.isAccessible = true; f.get(o) as? String }.getOrNull() ?: continue
            BVID_IN_VIEW.find(s)?.let { return it.value }
        }
        // ④ 递归非集合字段
        for (f in o.javaClass.declaredFields) {
            if (f.type.isPrimitive || f.type == String::class.java) continue
            if (List::class.java.isAssignableFrom(f.type) || Map::class.java.isAssignableFrom(f.type)) continue
            val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
            digBvid(v, depth + 1)?.let { return it }
        }
        return null
    }

    /** 反射取到的数值统一转 Long（int / Integer / long / Long 都收）。 */
    internal fun toLongSafe(v: Any?): Long? = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        else -> null
    }

    /**
     * 解析 `mm:ss` / `h:mm:ss` 成毫秒；解析不出返回 null。
     *
     * 进度文字控件形如 `12:34`、`1:02:03`，也可能是 `12:34 / 45:00`（取第一段）。
     */
    internal fun parseClock(text: String): Long? = runCatching {
        val head = text.trim().substringBefore(' ').substringBefore('/')
        if (head.isEmpty()) return null
        val parts = head.split(':')
        if (parts.size !in 2..3) return null
        var sec = 0L
        for (p in parts) {
            val v = p.trim().toLongOrNull() ?: return null
            if (v < 0) return null
            sec = sec * 60 + v
        }
        sec * 1000L
    }.getOrNull()

    /**
     * 调用宿主的 seek 方法。
     *
     * ★★ 2026-11-01 关键修复（用户：「有时能跳，但是跳到开头」）。
     *
     * 真机实证：`skip to=847848`（毫秒）执行后，播放位置变成了 **906ms** —— 也就是开头。
     * 原因：原来把 `toMs / 1000 = 847` 传给了 `int` 参数，而 **7.4.0 的 seek 接受毫秒**，
     * 847 被当成 847ms（0.85 秒）⇒ 每次都「跳回开头」。
     *
     * 现在：
     * - `int` / `long` 参数一律传**毫秒**（与 `getDuration()` 返回毫秒一致）；
     * - `boolean` 参数是「精确 seek」标志，传 true；
     * - `float` 参数（若有）按毫秒传，避免精度丢失。
     */
    internal fun invokeSeek(seek: Method, player: Any, toMs: Long) {
        val pts = seek.parameterTypes
        if (pts.isEmpty()) throw IllegalStateException("seek has no params")
        val args = ArrayList<Any?>(pts.size)
        for (p in pts) {
            args.add(
                when {
                    p == Int::class.javaPrimitiveType || p == java.lang.Integer::class.java ->
                        toMs.toInt()                       // ★ 毫秒，不是秒
                    p == Long::class.javaPrimitiveType || p == java.lang.Long::class.java -> toMs
                    p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java ->
                        true      // 第二个参数是「精确 seek」
                    p == Float::class.javaPrimitiveType || p == java.lang.Float::class.java ->
                        toMs.toFloat()
                    Number::class.java.isAssignableFrom(p) -> toMs
                    else -> throw IllegalStateException("unsupported seek signature ${seek}")
                },
            )
        }
        seek.invoke(player, *args.toTypedArray())
    }
}
