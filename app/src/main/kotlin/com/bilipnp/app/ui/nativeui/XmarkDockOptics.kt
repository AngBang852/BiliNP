package com.bilipnp.app.ui.nativeui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 圆角矩形折射透镜的数学核心。
 *
 * 曲线与方向取自 `Kyant0/AndroidLiquidGlass`（Apache-2.0，经 WeKit `ui/content/liquid/Lens.kt`
 * 与 InstallerX-Revived vendored 流通），`ui/nativeui/LensShader.kt` 是它的 AGSL equivalence；
 * 本文件是同一套公式的纯 Kotlin 版，既做 CPU 回退渲染，也做单测基准——两者数值必须一致。
 *
 * 与原式的关键差异（都是本项目上一版做错的地方）：
 *
 * 1. **曲线是 `circleMap`，不是 `smoothstep`，也不是 `band²`。**
 *    `circleMap(x) = 1 - sqrt(1 - x²)` 在 x→1 处导数为无穷大，于是边缘产生那条标志性的
 *    压缩带；`smoothstep` 在两端都是平的，玻璃就显得"软"、没有厚度。
 * 2. **位移只在 `refractionHeight` 带内发生。**
 *    `-sd >= H` 的像素原样输出，所以玻璃内部的文字清晰、不被放大。
 * 3. **位移方向由调用方取负（`refractionAmount = -A`）。**
 *    数学上是"把外面的像素拉进来"，观感是边缘把周围背景吸进玻璃。
 * 4. `depthEffect` 叠一个朝圆心的分量，让玻璃看起来有厚度；色散强度乘 `centered.x*centered.y`，
 *    所以彩虹光晕只出现在四个角。
 */
internal object XmarkDockOptics {
    /** 位移总量上限，避免异常参数把背景拉穿。 */
    const val MAX_DISPLACEMENT = 120f

    /** `circleMap(x) = 1 - sqrt(1 - x²)`，x 夹在 [0,1]。 */
    fun circleMap(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return 1f - sqrt(1f - t * t)
    }

    /** 圆角矩形有符号距离；`centered` 相对矩形中心。 */
    fun roundedSdf(cx: Float, cy: Float, halfW: Float, halfH: Float, radius: Float): Float {
        val r = radius.coerceIn(0f, min(halfW, halfH))
        val qx = abs(cx) - (halfW - r)
        val qy = abs(cy) - (halfH - r)
        val outside = sqrt(max(qx, 0f) * max(qx, 0f) + max(qy, 0f) * max(qy, 0f))
        return outside + min(max(qx, qy), 0f) - r
    }

    /**
     * 解析梯度（不是有限差分）。
     *
     * 原式 `gradSdRoundedRect` 分两支：在圆角外是 `sign(coord) * normalize(max(cornerCoord,0))`，
     * 在直边上是沿最近轴的单位向量。解析式没有步长误差，也就不会像有限差分那样随缩放漂移
     * （上一版用固定 `e = 1.5` 的差分，放大 2 倍后结果差了 0.006，测试都能测出来）。
     */
    fun normal(cx: Float, cy: Float, halfW: Float, halfH: Float, radius: Float, out: FloatArray) {
        val r = radius.coerceIn(0f, min(halfW, halfH))
        val ccx = abs(cx) - (halfW - r)
        val ccy = abs(cy) - (halfH - r)
        var nx: Float
        var ny: Float
        if (ccx >= 0f || ccy >= 0f) {
            val ox = max(ccx, 0f)
            val oy = max(ccy, 0f)
            val length = sqrt(ox * ox + oy * oy)
            if (length <= 1e-6f) { out[0] = 0f; out[1] = 0f; return }
            nx = ox / length
            ny = oy / length
            if (cx < 0f) nx = -nx
            if (cy < 0f) ny = -ny
        } else {
            val alongX = if (ccy <= ccx) 1f else 0f
            nx = if (cx < 0f) -alongX else alongX
            ny = if (cy < 0f) -(1f - alongX) else (1f - alongX)
        }
        out[0] = nx
        out[1] = ny
    }

    /**
     * 折射位移量（像素）。传 [amount] 为**负值**即原式的"向外取样"语义。
     *
     * @param edgeDistance `-sd`：边缘为 0，向内增大。
     */
    fun displacement(edgeDistance: Float, height: Float, amount: Float): Float {
        if (height <= 0f || amount == 0f) return 0f
        val remaining = height - edgeDistance
        if (remaining <= 0f) return 0f
        val d = circleMap(1f - edgeDistance / height) * amount
        return d.coerceIn(-MAX_DISPLACEMENT, MAX_DISPLACEMENT)
    }

    /**
     * 一次取样的偏移（dx, dy），含 `depthEffect` 的向心分量。
     *
     * [refractionAmount] 传 **正值**（"折射深度"），内部按参考实现取负 —— 与 [LensShader.configure]
     * 的同名 uniform 完全一致，这样 GPU 与 CPU 两条路径不会出现方向相反。
     *
     * @param x,y 表面局部坐标；[width],[height] 表面尺寸；[radius] 已按短边夹好。
     */
    @Suppress("LongParameterList")
    fun offset(
        x: Float, y: Float, width: Float, height: Float, radius: Float,
        refractionHeight: Float, refractionAmount: Float, depthEffect: Boolean,
        out: FloatArray,
    ) {
        val halfW = width * 0.5f
        val halfH = height * 0.5f
        val cx = x - halfW
        val cy = y - halfH
        val sd = roundedSdf(cx, cy, halfW, halfH, radius)
        val edgeDistance = -sd
        // 参考实现：setFloatUniform("refractionAmount", -amount)，位移因此指向内部。
        val d = displacement(edgeDistance, refractionHeight, -refractionAmount)
        if (d == 0f) { out[0] = 0f; out[1] = 0f; return }
        // 参考实现：`gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y))`。
        normal(cx, cy, halfW, halfH, min(radius * 1.5f, min(halfW, halfH)), out)
        if (depthEffect) {
            val length = sqrt(cx * cx + cy * cy)
            if (length > 1e-6f) {
                out[0] += cx / length
                out[1] += cy / length
                val normalise = sqrt(out[0] * out[0] + out[1] * out[1])
                if (normalise > 1e-6f) { out[0] /= normalise; out[1] /= normalise }
            }
        }
        out[0] *= d
        out[1] *= d
    }

    /** 边缘距离 `-sd`：边缘为 0、向内增大、外侧为负。供渲染与测试共用。 */
    fun edgeDistanceOf(x: Float, y: Float, width: Float, height: Float, radius: Float): Float {
        val halfW = width * 0.5f
        val halfH = height * 0.5f
        return -roundedSdf(x - halfW, y - halfH, halfW, halfH, radius)
    }

    /**
     * 色散的空间权重：`(cx*cy)/(halfW*halfH)`，四角为 ±1，四边与中心为 0。
     *
     * 这就是为什么彩虹边只出现在圆角处——原式用的正是这一项。
     */
    fun dispersionWeight(x: Float, y: Float, width: Float, height: Float): Float {
        val halfW = max(1e-6f, width * 0.5f)
        val halfH = max(1e-6f, height * 0.5f)
        val cx = x - halfW
        val cy = y - halfH
        return ((cx * cy) / (halfW * halfH)).coerceIn(-1f, 1f)
    }

    /**
     * 双线性取一个颜色通道；坐标系是位图像素。
     */
    fun bilinear(pixels: IntArray, width: Int, height: Int, x: Float, y: Float): Int {
        val sx = x.coerceIn(0f, (width - 1).toFloat())
        val sy = y.coerceIn(0f, (height - 1).toFloat())
        val x0 = sx.toInt(); val y0 = sy.toInt()
        val x1 = min(x0 + 1, width - 1); val y1 = min(y0 + 1, height - 1)
        val fx = sx - x0; val fy = sy - y0
        val a = pixels[y0 * width + x0]; val b = pixels[y0 * width + x1]
        val c = pixels[y1 * width + x0]; val d = pixels[y1 * width + x1]
        fun channel(shift: Int): Int {
            val top = ((a ushr shift) and 255) * (1f - fx) + ((b ushr shift) and 255) * fx
            val bottom = ((c ushr shift) and 255) * (1f - fx) + ((d ushr shift) and 255) * fx
            return (top * (1f - fy) + bottom * fy + 0.5f).toInt().coerceIn(0, 255)
        }
        return (255 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /**
     * CPU 版一次取样：与 [LensShader] 的片元着色器逐像素对应（含 7 次色散采样）。
     *
     * [tile]/[tileWidth]/[tileHeight] 是被取样的背景切块，[originX]/[originY] 是表面 (0,0) 在切块
     * 里的位置。[localX]/[localY] 是表面局部坐标。
     */
    @Suppress("LongParameterList")
    fun shade(
        tile: IntArray, tileWidth: Int, tileHeight: Int,
        originX: Float, originY: Float,
        localX: Float, localY: Float,
        width: Float, height: Float, radius: Float,
        refractionHeight: Float, refractionAmount: Float,
        depthEffect: Boolean, aberration: Float,
        rimWidth: Float, rimBright: Float, tint: Float,
        normalOut: FloatArray,
    ): Int {
        val offset = normalOut
        offset(localX, localY, width, height, radius, refractionHeight, refractionAmount, depthEffect, offset)
        val sx = originX + localX + offset[0]
        val sy = originY + localY + offset[1]
        // 边缘高光：只在 rimWidth 带内、随边缘距离线性淡出。
        val halfW = width * 0.5f
        val halfH = height * 0.5f
        val edgeDistance = -roundedSdf(localX - halfW, localY - halfH, halfW, halfH, radius)
        val rim = if (rimWidth > 0f && edgeDistance >= 0f) {
            (1f - (edgeDistance / rimWidth).coerceIn(0f, 1f)) * rimBright
        } else 0f

        if (aberration <= 0f) {
            val packed = bilinear(tile, tileWidth, tileHeight, sx, sy)
            return applySurface(packed, rim, tint)
        }
        // 七次采样，红→橙→黄→绿→青→蓝→紫，权重同原式。
        val weight = dispersionWeight(localX, localY, width, height) * aberration
        val dx = offset[0] * weight
        val dy = offset[1] * weight
        var r = 0f; var g = 0f; var b = 0f; var a = 0f
        fun tap(fx: Float, fy: Float, kr: Float, kg: Float, kb: Float, ka: Float) {
            val c = bilinear(tile, tileWidth, tileHeight, sx + dx * fx, sy + dy * fy)
            r += ((c ushr 16) and 255) * kr
            g += ((c ushr 8) and 255) * kg
            b += (c and 255) * kb
            a += ((c ushr 24) and 255) * ka
        }
        tap(1f, 1f, 1f / 3.5f, 0f, 0f, 1f / 7f)
        tap(2f / 3f, 2f / 3f, 1f / 3.5f, 1f / 7f, 0f, 1f / 7f)
        tap(1f / 3f, 1f / 3f, 1f / 3.5f, 1f / 3.5f, 0f, 1f / 7f)
        tap(0f, 0f, 0f, 1f / 3.5f, 0f, 1f / 7f)
        tap(-1f / 3f, -1f / 3f, 0f, 1f / 3.5f, 1f / 3f, 1f / 7f)
        tap(-2f / 3f, -2f / 3f, 0f, 0f, 1f / 3f, 1f / 7f)
        tap(-1f, -1f, 1f / 7f, 0f, 1f / 3f, 1f / 7f)
        val packed = (a.roundToInt().coerceIn(0, 255) shl 24) or
            (r.roundToInt().coerceIn(0, 255) shl 16) or
            (g.roundToInt().coerceIn(0, 255) shl 8) or
            b.roundToInt().coerceIn(0, 255)
        return applySurface(packed, rim, tint)
    }

    /** `mix(color, white, tint) + rim`，与着色器表面层一致。 */
    fun applySurface(packed: Int, rim: Float, tint: Float): Int {
        fun channel(shift: Int): Int {
            val v = (packed ushr shift) and 255
            val mixed = if (tint <= 0f) v.toFloat() else v + (255 - v) * tint
            return (mixed + rim).roundToInt().coerceIn(0, 255)
        }
        return (255 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

}
