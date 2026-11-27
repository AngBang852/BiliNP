package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs


/**
 * 把 CPU 光学路径**真的渲染出来**，而不是只做数值断言。
 *
 * 单元测试能证明公式自洽，却证明不了「玻璃里到底显示什么」。这个测试构造一张模拟背景
 * （渐变 + 每 24px 一条细竖线当"文字笔画" + 四角色块），在 240x96 的表面上逐像素跑
 * [XmarkDockOptics.shade]，把「无透镜 / 有透镜 / 带色散」三张图写到 `build/lens-preview` 目录下的
 * BMP 文件（Android 单测里没有 java.awt，所以手写 24 位 BMP；主机侧再转 PNG 看图）。
 *
 * 断言的三条性质，都是**只看数值断言看不出来、必须出图才能确认**的：
 *
 * 1. 玻璃内部（离边缘超过折射带宽）与背景逐像素相同 —— 文字不被放大、不被移动；
 * 2. 折射带内必须有位移，且带外没有；
 * 3. 色散只在四个角出现，四条直边上红蓝通道必须相等。
 */
class LensRenderTest {
    private val surfaceW = 240
    private val surfaceH = 96
    private val radius = 48f
    private val refractionHeight = 24f
    private val refractionAmount = 24f
    private val tileW = 360
    private val tileH = 200
    private val originX = 60f
    private val originY = 52f

    @Test fun rendersPreviewAndChecksTheThreeVisibleProperties() {
        val tile = background(tileW, tileH)
        val plain = IntArray(surfaceW * surfaceH)
        val lensed = IntArray(surfaceW * surfaceH)
        val fringed = IntArray(surfaceW * surfaceH)
        val normal = FloatArray(2)

        for (y in 0 until surfaceH) {
            for (x in 0 until surfaceW) {
                val lx = x + 0.5f
                val ly = y + 0.5f
                plain[y * surfaceW + x] =
                    XmarkDockOptics.bilinear(tile, tileW, tileH, originX + lx, originY + ly)
                lensed[y * surfaceW + x] = XmarkDockOptics.shade(
                    tile, tileW, tileH, originX, originY, lx, ly,
                    surfaceW.toFloat(), surfaceH.toFloat(), radius,
                    refractionHeight, refractionAmount, false, 0f,
                    0f, 0f, 0f, normal,
                )
                fringed[y * surfaceW + x] = XmarkDockOptics.shade(
                    tile, tileW, tileH, originX, originY, lx, ly,
                    surfaceW.toFloat(), surfaceH.toFloat(), radius,
                    refractionHeight, refractionAmount, false, 0.5f,
                    0f, 0f, 0f, normal,
                )
            }
        }

        var interior = 0
        var interiorDisplaced = 0
        var bandPixels = 0
        var bandDisplaced = 0
        val offset = FloatArray(2)
        for (y in 0 until surfaceH) {
            for (x in 0 until surfaceW) {
                val edgeDistance = XmarkDockOptics.edgeDistanceOf(
                    x + 0.5f, y + 0.5f, surfaceW.toFloat(), surfaceH.toFloat(), radius)
                XmarkDockOptics.offset(x + 0.5f, y + 0.5f, surfaceW.toFloat(), surfaceH.toFloat(),
                    radius, refractionHeight, refractionAmount, false, offset)
                val moved = abs(offset[0]) > 0.01f || abs(offset[1]) > 0.01f
                if (edgeDistance >= refractionHeight) {
                    interior++
                    if (moved) interiorDisplaced++
                    assertEquals("interior pixel ($x,$y) must equal the backdrop",
                        plain[y * surfaceW + x], lensed[y * surfaceW + x])
                } else if (edgeDistance >= 0f) {
                    bandPixels++
                    if (moved) bandDisplaced++
                }
            }
        }
        assertTrue("interior must be large, got $interior", interior > 6000)
        assertEquals("interior must never be displaced", 0, interiorDisplaced)
        assertTrue("rim band must exist, got $bandPixels", bandPixels > 1500)
        // 带内越靠近 H 位移越趋近 0（circleMap(0) = 0），所以不要求 100%；
        // 但至少九成带内像素必须真的在动，否则透镜等于没开。
        assertTrue("most in-band pixels must move: $bandDisplaced / $bandPixels",
            bandDisplaced > bandPixels * 0.9f)

        // 四条直边的中点：色散权重 0 ⇒ 红蓝不被拆开
        val midY = surfaceH / 2
        val midX = surfaceW / 2
        for ((x, y) in listOf(1 to midY, surfaceW - 2 to midY, midX to 1, midX to surfaceH - 2)) {
            val a = lensed[y * surfaceW + x]
            val b = fringed[y * surfaceW + x]
            assertEquals("edge ($x,$y) red must not fringe", red(a), red(b))
            assertEquals("edge ($x,$y) blue must not fringe", blue(a), blue(b))
        }
        // 左上角：色散必须把红蓝拆开
        val cornerA = lensed[3 * surfaceW + 4]
        val cornerB = fringed[3 * surfaceW + 4]
        assertTrue("corner must fringe: ${red(cornerA)}/${blue(cornerA)} vs ${red(cornerB)}/${blue(cornerB)}",
            abs(red(cornerA) - red(cornerB)) + abs(blue(cornerA) - blue(cornerB)) > 0)

        writeBmp(plain, surfaceW, surfaceH, "lens-plain.bmp")
        writeBmp(lensed, surfaceW, surfaceH, "lens-refraction.bmp")
        writeBmp(fringed, surfaceW, surfaceH, "lens-dispersion.bmp")
        writeBmp(zoom(lensed, 3), surfaceW * 3, surfaceH * 3, "lens-refraction-3x.bmp")
        writeBmp(zoom(fringed, 3), surfaceW * 3, surfaceH * 3, "lens-dispersion-3x.bmp")
    }

    /**
     * 模拟背景：横向彩色渐变 + 每 24px 一条 2px 深竖线（"文字笔画"）+ 四角色块。
     * 细竖线是判据核心：玻璃内部若有缩放或位移，线宽与位置会变，出图一眼可辨。
     */
    private fun background(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        var r = 40 + x * 180 / w
        var g = 120 + (h - y) * 100 / h
        var b = 200 - x * 120 / w
        if (x % 24 < 2) { r = 20; g = 20; b = 20 }
        val inCorner = (x < 48 && y < 48) || (x > w - 48 && y < 48) ||
            (x < 48 && y > h - 48) || (x > w - 48 && y > h - 48)
        if (inCorner) { r = (r + 210) / 2; g = (g + 40) / 2; b = (b + 40) / 2 }
        (255 shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun zoom(source: IntArray, factor: Int): IntArray {
        val w = surfaceW * factor
        val h = surfaceH * factor
        return IntArray(w * h) { i ->
            source[(i / w / factor) * surfaceW + (i % w) / factor]
        }
    }

    /** 24 位 BMP，行序自下而上、BGR、4 字节对齐（Android 单测没有 java.awt）。 */
    private fun writeBmp(pixels: IntArray, w: Int, h: Int, name: String) {
        val rowSize = ((w * 3 + 3) / 4) * 4
        val imageSize = rowSize * h
        val fileSize = 54 + imageSize
        val dir = File(System.getProperty("user.dir"), "build/lens-preview")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
            fun le32(v: Int) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
            }
            out.write('B'.code); out.write('M'.code)
            le32(fileSize); le16(0); le16(0); le32(54)
            le32(40); le32(w); le32(h); le16(1); le16(24)
            le32(0); le32(imageSize); le32(2835); le32(2835); le32(0); le32(0)
            val pad = ByteArray(rowSize - w * 3)
            for (row in h - 1 downTo 0) {
                for (col in 0 until w) {
                    val c = pixels[row * w + col]
                    out.write(c and 0xFF)
                    out.write((c shr 8) and 0xFF)
                    out.write((c shr 16) and 0xFF)
                }
                out.write(pad)
            }
        }
    }

    private fun red(color: Int) = (color ushr 16) and 255
    private fun blue(color: Int) = color and 255
}
