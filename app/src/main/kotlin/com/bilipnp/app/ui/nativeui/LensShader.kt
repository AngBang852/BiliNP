package com.bilipnp.app.ui.nativeui

import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 圆角矩形折射透镜的 AGSL 实现。
 *
 * 曲线与方向取自 `Kyant0/AndroidLiquidGlass`（Apache-2.0，经 WeKit `ui/content/liquid/Lens.kt`）；
 * 本文件把它的两个着色器（单次采样 / 七次色散采样）合成为一个，用 `aberration <= 0` 分支切换，
 * 并额外接收表面层参数（rim / tint），省掉宿主层再叠一遍绘制。
 *
 * 三个必须记住的细节，都是本项目踩过的坑：
 *
 * 1. **AGSL 不认输入 shader 的 `setLocalMatrix()`。**
 *    `BitmapShader` 作为 `uniform shader` 传入时，它的 local matrix 被忽略，采样坐标被直接当作
 *    位图像素 —— 这就是"玻璃里显示的是别处的图像"的直接原因。因此坐标变换必须做成 uniform
 *    （[backdropScale] / [backdropOffset]）在 shader 内自己算。
 * 2. **`refractionAmount` 传负值。** 原式 `setFloatUniform("refractionAmount", -scaledRefractionAmount)`，
 *    于是 `coord + d * grad` 指向内部，观感是边缘把周围背景吸进玻璃。
 * 3. **色散强度乘 `centered.x * centered.y`。** 彩虹光晕只在四个角，不在四条边。
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object LensShader {
    const val SOURCE = """
        uniform shader backdrop;
        uniform float2 size;
        uniform float2 origin;
        uniform float2 backdropScale;
        uniform float2 backdropOffset;
        uniform float radius;
        uniform float refractionHeight;
        uniform float refractionAmount;
        uniform float depthEffect;
        uniform float aberration;
        uniform float rimWidth;
        uniform float rimBright;
        uniform float tint;

        float circleMap(float x) {
            float t = clamp(x, 0.0, 1.0);
            return 1.0 - sqrt(1.0 - t * t);
        }

        float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
            float2 corner = abs(coord) - (halfSize - float2(radius));
            float outside = length(max(corner, 0.0)) - radius;
            float inside = min(max(corner.x, corner.y), 0.0);
            return outside + inside;
        }

        float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
            float2 corner = abs(coord) - (halfSize - float2(radius));
            if (corner.x >= 0.0 || corner.y >= 0.0) {
                float2 v = max(corner, 0.0);
                float len = length(v);
                float2 n = len > 1e-6 ? v / len : float2(0.0);
                return sign(coord) * n;
            }
            float alongX = step(corner.y, corner.x);
            return sign(coord) * float2(alongX, 1.0 - alongX);
        }

        half4 main(float2 coord) {
            float2 halfSize = size * 0.5;
            float2 centered = coord - origin - halfSize;
            float r = min(radius, min(halfSize.x, halfSize.y));

            float sd = sdRoundedRect(centered, halfSize, r);
            float2 gradRadiusHalf = float2(min(r * 1.5, min(halfSize.x, halfSize.y)));
            float gradRadius = gradRadiusHalf.x;

            float offsetAmount = 0.0;
            float rim = 0.0;
            float2 grad = float2(0.0);
            if (-sd < refractionHeight) {
                float d = circleMap(1.0 - (-sd) / max(refractionHeight, 0.001)) * refractionAmount;
                float2 g = normalize(gradSdRoundedRect(centered, halfSize, gradRadius) + float2(1e-5));
                if (depthEffect > 0.5) {
                    float len = length(centered);
                    if (len > 1e-6) g = normalize(g + centered / len);
                }
                grad = g;
                offsetAmount = d;
            }
            if (rimWidth > 0.0 && sd < 0.0) {
                rim = (1.0 - clamp((-sd) / rimWidth, 0.0, 1.0)) * rimBright;
            }

            // 表面坐标 -> 背景位图像素
            float2 step2 = grad * offsetAmount * backdropScale;
            float2 base = coord * backdropScale + backdropOffset;

            half4 col;
            if (aberration <= 0.0) {
                col = backdrop.eval(base + step2);
            } else {
                float weight = aberration * ((centered.x * centered.y) /
                    max(halfSize.x * halfSize.y, 1e-6));
                float2 spread = step2 * clamp(weight, -1.0, 1.0);
                half4 acc = half4(0.0);
                half4 c;
                c = backdrop.eval(base + spread);                acc += half4(c.r / 3.5, 0.0, 0.0, c.a / 7.0);
                c = backdrop.eval(base + spread * (2.0 / 3.0));  acc += half4(c.r / 3.5, c.g / 7.0, 0.0, c.a / 7.0);
                c = backdrop.eval(base + spread * (1.0 / 3.0));  acc += half4(c.r / 3.5, c.g / 3.5, 0.0, c.a / 7.0);
                c = backdrop.eval(base);                         acc += half4(0.0, c.g / 3.5, 0.0, c.a / 7.0);
                c = backdrop.eval(base - spread * (1.0 / 3.0));  acc += half4(0.0, c.g / 3.5, c.b / 3.0, c.a / 7.0);
                c = backdrop.eval(base - spread * (2.0 / 3.0));  acc += half4(0.0, 0.0, c.b / 3.0, c.a / 7.0);
                c = backdrop.eval(base - spread);                acc += half4(c.r / 7.0, 0.0, c.b / 3.0, c.a / 7.0);
                col = acc;
            }
            float3 rgb = mix(col.rgb, float3(1.0), tint) + float3(rim);
            return half4(half3(rgb), col.a);
        }
    """

    fun create(): RuntimeShader = RuntimeShader(SOURCE)

    /** 上传一个表面矩形；[origin] 是该表面在自己的 canvas 里的左上角。 */
    @Suppress("LongParameterList")
    fun configure(
        shader: RuntimeShader,
        backdrop: Shader,
        rect: RectF,
        radius: Float,
        refractionHeight: Float,
        refractionAmount: Float,
        depthEffect: Boolean,
        aberration: Float,
        rimWidth: Float,
        rimBright: Float,
        tint: Float,
        backdropScale: Float,
        backdropOffsetX: Float,
        backdropOffsetY: Float,
    ) {
        shader.setInputShader("backdrop", backdrop)
        shader.setFloatUniform("size", rect.width(), rect.height())
        shader.setFloatUniform("origin", rect.left, rect.top)
        shader.setFloatUniform("backdropScale", backdropScale, backdropScale)
        shader.setFloatUniform("backdropOffset", backdropOffsetX, backdropOffsetY)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("refractionHeight", refractionHeight)
        // 原式传负值：位移指向内部，观感是边缘把周围背景吸进来。
        shader.setFloatUniform("refractionAmount", -refractionAmount)
        shader.setFloatUniform("depthEffect", if (depthEffect) 1f else 0f)
        shader.setFloatUniform("aberration", aberration)
        shader.setFloatUniform("rimWidth", rimWidth)
        shader.setFloatUniform("rimBright", rimBright)
        shader.setFloatUniform("tint", tint)
    }
}
