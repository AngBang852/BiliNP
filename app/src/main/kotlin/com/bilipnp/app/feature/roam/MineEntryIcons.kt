package com.bilipnp.app.feature.roam

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.core.hook.IHookBridge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「我的页入口图标流水线」（2026-12-31 审核修复 P2-2：从 MineEntryFeature.kt 搬出，10 个成员 / 约 188 行）。
 *
 * 内容：内嵌 PNG 的 ENTRY_ICON_B64 / ICON_INK_RATIO、iconBytes / iconBitmap（+缓存）、
 * paddedIcon / paddedMusicIcon（按宿主图标内边距缩放）、entryIconFileUrl / musicIconFileUrl（落盘给
 * `file://` 用）、cachedFileUrl / cachedMusicIconUrl。闭包不引用外部成员。
 * 原 MineEntryFeature 保留 4 个入口的薄委托（见其文件头）。
 */
internal object MineEntryIcons {

    /**
     * 图标墨迹占图标槽位的比例。
     *
     * 真机实测（2026-10-21，截屏后按像素量）：宿主「更多服务」列表里的图标槽约 82px，
     * 宿主自己的图标墨迹 60~78px（客服 66、听视频 62、设置 78）；用户给的图是满幅的（96/96），
     * 直接铺满会明显比同排大一圈。取 0.78 ⇒ 墨迹 ≈ 64px，落在宿主区间内。
     */
    private const val ICON_INK_RATIO = 0.78f

    /** 入口图标（96×96 PNG 的 Base64；由 `图标\透明android-icons.zip` 的 192 图缩放而来）。 */
    private val ENTRY_ICON_B64: String =
        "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"


    /** 落盘图标的 `file://` 地址（缓存）。 */
    @Volatile
    private var cachedFileUrl: String? = null


    private fun iconBytes(): ByteArray? = runCatching {
        android.util.Base64.decode(ENTRY_ICON_B64, android.util.Base64.DEFAULT)
    }.getOrNull()

    /**
     * 把（已按 [ICON_INK_RATIO] 收过的）图标写到宿主外部私有目录，返回 `file://` 地址。
     *
     * ★ 2026-10-21 真机取证：**`item.icon` 为空是「按钮样式下整个『更多服务』分区不渲染」的嫌疑根因**——
     * 列表样式/默认样式下空 icon 没事，但宫格（style=1）那条分支下宿主按 icon 决定视图类型，
     * 空值会让整组渲染塌掉（实测：分区标题在、内容空白、只剩分页指示点）。
     * 所以这里给一个**真实可加载的地址**：宿主加载成功就按它自己的规则画（与同排图标同一管线），
     * 加载失败也还有 [hookIconBind] 里那一次兜底 setImageDrawable。
     */
    internal fun entryIconFileUrl(ctx: Context): String? {
        cachedFileUrl?.let { return it }
        val bmp = paddedIcon(192) ?: return null
        return runCatching {
            val dir = File(ctx.getExternalFilesDir(null), "bilipnp").apply { mkdirs() }
            val out = File(dir, "mine_entry.png")
            val ms = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, ms)
            val bytes = ms.toByteArray()
            if (!out.isFile || out.length() != bytes.size.toLong()) out.writeBytes(bytes)
            "file://${out.absolutePath}".also {
                cachedFileUrl = it
                Logger.i("roam", "mine_entry icon file ready: bytes=${bytes.size}")
            }
        }.getOrElse {
            Logger.w("roam", "mine_entry icon write failed: ${it.javaClass.simpleName}")
            null
        }
    }

    /** 解码内嵌的原始图标（用户提供的透明 PNG）。 */
    private fun iconBitmap(): android.graphics.Bitmap? = runCatching {
        iconBytes()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }.getOrNull()

    /**
     * 把用户这张**满幅**图标收进宿主图标槽的观感里：同排宿主图标墨迹约占槽位 0.6~0.88
     * （真机实测 设置 78/82、客服 66/82、听视频 62/82），用户图墨迹 100% ⇒ 取 0.78 居中缩放。
     */
    internal fun paddedIcon(size: Int): android.graphics.Bitmap? {
        val art = iconBitmap() ?: return null
        val side = if (size > 0) size else 120
        return runCatching {
            val out = android.graphics.Bitmap.createBitmap(
                side, side, android.graphics.Bitmap.Config.ARGB_8888,
            )
            val c = android.graphics.Canvas(out)
            val p = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG,
            )
            val ink = (side * ICON_INK_RATIO).toInt()
            val off = (side - ink) / 2
            c.drawBitmap(
                art, null,
                android.graphics.Rect(off, off, off + ink, off + ink),
                p,
            )
            out
        }.getOrNull()
    }

    // ---- 音乐播放器入口图标（2026-12-18）：自绘音符，96×96 → 192×192，墨迹比例同 0.78 ----

    private var cachedMusicIconUrl: String? = null

    internal fun musicIconFileUrl(ctx: Context): String? {
        cachedMusicIconUrl?.let { return it }
        return runCatching {
            val dir = File(ctx.getExternalFilesDir(null), "bilipnp").apply { mkdirs() }
            val out = File(dir, "mine_music.png")
            val ms = java.io.ByteArrayOutputStream()
            paddedMusicIcon(192).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, ms)
            val bytes = ms.toByteArray()
            if (!out.isFile || out.length() != bytes.size.toLong()) out.writeBytes(bytes)
            "file://${out.absolutePath}".also {
                cachedMusicIconUrl = it
                Logger.i("roam", "mine_music icon file ready: bytes=${bytes.size}")
            }
        }.getOrNull()
    }

    internal fun paddedMusicIcon(size: Int): android.graphics.Bitmap {
        val side = if (size > 0) size else 120
        val out = android.graphics.Bitmap.createBitmap(side, side, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val ink = side * ICON_INK_RATIO
        val off = (side - ink) / 2f
        c.save()
        c.translate(off, off)
        c.scale(ink / 48f, ink / 48f)
        p.color = 0xFFFB7299.toInt()
        p.style = android.graphics.Paint.Style.FILL
        c.drawOval(6f, 30f, 20f, 42f, p)
        c.drawOval(26f, 26f, 40f, 38f, p)
        p.style = android.graphics.Paint.Style.STROKE
        p.strokeWidth = 3.4f
        p.strokeCap = android.graphics.Paint.Cap.ROUND
        c.drawLine(19f, 36f, 19f, 10f, p)
        c.drawLine(39f, 32f, 39f, 6f, p)
        c.drawLine(19f, 10f, 39f, 6f, p)
        c.restore()
        return out
    }


}
