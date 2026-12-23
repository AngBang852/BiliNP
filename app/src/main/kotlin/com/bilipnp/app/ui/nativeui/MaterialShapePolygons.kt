/*
 * Copyright 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.bilipnp.app.ui.nativeui

import android.graphics.Matrix
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.circle
import androidx.graphics.shapes.star
import androidx.graphics.shapes.transformed
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Material 3 Expressive 形状集（仅取打包加载动画用到的 7 个形状 + 确定进度的 Circle/SoftBurst）。
 *
 * 形状定义逐项移植自 AOSP `androidx.compose.material3.MaterialShapes`（Apache-2.0，见文件头），
 * 只把 Compose 的 `Offset` / `Matrix` 换成纯 Kotlin 浮点与 `android.graphics.Matrix`，
 * 依赖官方 `androidx.graphics:graphics-shapes` 生成 RoundedPolygon —— 与 Android 16 的
 * `LoadingIndicatorDefaults.IndeterminateIndicatorPolygons` 完全同源、同参数、同顺序。
 */
internal object MaterialShapePolygons {

    private val cornerRound15 = CornerRounding(radius = .15f)
    private val cornerRound20 = CornerRounding(radius = .2f)
    private val cornerRound30 = CornerRounding(radius = .3f)
    private val cornerRound50 = CornerRounding(radius = .5f)
    private val cornerRound100 = CornerRounding(radius = 1f)

    private val rotateNeg45 = Matrix().apply { postRotate(-45f) }
    private val rotateNeg90 = Matrix().apply { postRotate(-90f) }

    /** 与 MaterialShapes.Circle 相同（10 顶点圆）。 */
    val Circle: RoundedPolygon by lazy { RoundedPolygon.circle(numVertices = 10).normalized() }

    /** 波浪/锯齿圆 —— 加载动画的第一帧就是它。 */
    val SoftBurst: RoundedPolygon by lazy { softBurst().normalized() }

    val Cookie9Sided: RoundedPolygon by lazy { cookie9().normalized() }
    val Pentagon: RoundedPolygon by lazy { pentagon().normalized() }
    val Pill: RoundedPolygon by lazy { pill().normalized() }
    val Sunny: RoundedPolygon by lazy { sunny().normalized() }
    val Cookie4Sided: RoundedPolygon by lazy { cookie4().normalized() }
    val Oval: RoundedPolygon by lazy { oval().normalized() }

    /**
     * 官方 `LoadingIndicatorDefaults.IndeterminateIndicatorPolygons` 的原顺序：
     * SoftBurst → Cookie9Sided → Pentagon → Pill → Sunny → Cookie4Sided → Oval →（回到 SoftBurst）。
     */
    val indeterminate: List<RoundedPolygon> =
        listOf(SoftBurst, Cookie9Sided, Pentagon, Pill, Sunny, Cookie4Sided, Oval)

    /**
     * 官方 `LoadingIndicatorDefaults.DeterminateIndicatorPolygons`：
     * 旋转 360/20° 的 Circle → SoftBurst。
     */
    val determinate: List<RoundedPolygon> = listOf(
        Circle.transformed(Matrix().apply { postRotate(360f / 20f) }),
        SoftBurst,
    )

    // ───────────────────────── 以下为 MaterialShapes.kt 的移植 ─────────────────────────

    private fun oval(): RoundedPolygon {
        val m = Matrix().apply { postScale(1f, 0.64f) }
        return RoundedPolygon.circle().transformed(m).transformed(rotateNeg45)
    }

    private fun pill(): RoundedPolygon {
        return customPolygon(
            listOf(
                PointNRound(0.961f, 0.039f, CornerRounding(0.426f)),
                PointNRound(1.001f, 0.428f),
                PointNRound(1.000f, 0.609f, CornerRounding(1.000f)),
            ),
            reps = 2,
            mirroring = true,
        )
    }

    private fun pentagon(): RoundedPolygon {
        return customPolygon(
            listOf(
                PointNRound(0.500f, -0.009f, CornerRounding(0.172f)),
                PointNRound(1.030f, 0.365f, CornerRounding(0.164f)),
                PointNRound(0.828f, 0.970f, CornerRounding(0.169f)),
            ),
            reps = 1,
            mirroring = true,
        )
    }

    private fun sunny(): RoundedPolygon {
        return RoundedPolygon.star(
            numVerticesPerRadius = 8,
            innerRadius = .8f,
            rounding = cornerRound15,
        )
    }

    private fun cookie4(): RoundedPolygon {
        return customPolygon(
            listOf(
                PointNRound(1.237f, 1.236f, CornerRounding(0.258f)),
                PointNRound(0.500f, 0.918f, CornerRounding(0.233f)),
            ),
            reps = 4,
        )
    }

    private fun cookie9(): RoundedPolygon {
        return RoundedPolygon.star(
            numVerticesPerRadius = 9,
            innerRadius = .8f,
            rounding = cornerRound50,
        ).transformed(rotateNeg90)
    }

    private fun softBurst(): RoundedPolygon {
        return customPolygon(
            listOf(
                PointNRound(0.193f, 0.277f, CornerRounding(0.053f)),
                PointNRound(0.176f, 0.055f, CornerRounding(0.053f)),
            ),
            reps = 10,
        )
    }

    private data class PointNRound(
        val x: Float,
        val y: Float,
        val r: CornerRounding = CornerRounding.Unrounded,
    )

    @Suppress("PrimitiveInCollection")
    private fun doRepeat(
        points: List<PointNRound>,
        reps: Int,
        centerX: Float,
        centerY: Float,
        mirroring: Boolean,
    ): List<PointNRound> =
        if (mirroring) {
            buildList {
                val angles = points.map { angleDegrees(it.x - centerX, it.y - centerY) }
                val distances = points.map { hypot(it.x - centerX, it.y - centerY) }
                val actualReps = reps * 2
                val sectionAngle = 360f / actualReps
                repeat(actualReps) { it ->
                    points.indices.forEach { index ->
                        val i = if (it % 2 == 0) index else points.lastIndex - index
                        if (i > 0 || it % 2 == 0) {
                            val a = (
                                sectionAngle * it +
                                    if (it % 2 == 0) angles[i]
                                    else sectionAngle - angles[i] + 2 * angles[0]
                                ).toRadians()
                            add(
                                PointNRound(
                                    cos(a) * distances[i] + centerX,
                                    sin(a) * distances[i] + centerY,
                                    points[i].r,
                                )
                            )
                        }
                    }
                }
            }
        } else {
            val np = points.size
            (0 until np * reps).map {
                val point = points[it % np]
                val angle = ((it / np) * 360f / reps).toRadians()
                val offX = point.x - centerX
                val offY = point.y - centerY
                PointNRound(
                    offX * cos(angle) - offY * sin(angle) + centerX,
                    offX * sin(angle) + offY * cos(angle) + centerY,
                    point.r,
                )
            }
        }

    private fun Float.toRadians(): Float = this / 360f * 2 * PI.toFloat()

    private fun angleDegrees(x: Float, y: Float): Float = atan2(y, x) * 180f / PI.toFloat()

    private fun customPolygon(
        pnr: List<PointNRound>,
        reps: Int,
        centerX: Float = 0.5f,
        centerY: Float = 0.5f,
        mirroring: Boolean = false,
    ): RoundedPolygon {
        val actualPoints = doRepeat(pnr, reps, centerX, centerY, mirroring)
        return RoundedPolygon(
            vertices = FloatArray(actualPoints.size * 2) { ix ->
                actualPoints[ix / 2].let { if (ix % 2 == 0) it.x else it.y }
            },
            perVertexRounding = buildList { for (p in actualPoints) add(p.r) },
            centerX = centerX,
            centerY = centerY,
        )
    }
}
