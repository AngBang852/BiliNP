package com.bilipnp.app.ui.nativeui

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/** One small program instance per *drawable*, two immutable wallpaper bitmaps per *window*.
 * Drawable shaders are never shared or mutated across render nodes. The program samples only the
 * module's precomposed wallpaper: no window pixels, PixelCopy, view draws or offscreen layers.
 */
internal class NativeCardOptics {
    private var api: Api33? = null
    private var disabled = false
    private val location = IntArray(2)
    private val sceneLocation = IntArray(2)

    fun draw(canvas: Canvas, owner: View, scene: WallpaperSurface, frame: WallpaperSurface.Frame,
             rect: RectF, radius: Float, alpha: Int): Boolean {
        if (Build.VERSION.SDK_INT < 33 || !canvas.isHardwareAccelerated || disabled || alpha <= 0 ||
            scene.crossWindowBlur || scene.width <= 0 || scene.height <= 0 || frame.error != null ||
            frame.wallpaper.isRecycled || frame.glass.isRecycled) return false
        owner.getLocationInWindow(location)
        scene.getLocationInWindow(sceneLocation)
        val vx = location[0] - sceneLocation[0]
        val vy = location[1] - sceneLocation[1]
        // Don't spend fragment time or track invalidations on cards well outside the viewport.
        if (vx + rect.right < 0 || vy + rect.bottom < 0 || vx + rect.left > scene.width || vy + rect.top > scene.height) return false
        return try {
            val gpu = api ?: Api33().also { api = it }
            val s = owner.resources.displayMetrics.density
            gpu.draw(canvas, frame, rect, radius, alpha, s,
                vx.toFloat(), vy.toFloat(), scene.width, scene.height,
                owner.scaleX, owner.scaleY, UiPrefs.values)
            scene.trackCard(owner)
            if (!logged) {
                logged = true
                android.util.Log.i("BiliNP-NativeUI", "native card gpu optics active=1 source=wallpaper " +
                    "sharp=${frame.wallpaper.width}x${frame.wallpaper.height} low=${frame.glass.width}x${frame.glass.height} " +
                    "blur=${UiPrefs.values.blur} api=${Build.VERSION.SDK_INT}")
            }
            true
        } catch (_: RuntimeException) { fallback(); false }
          catch (_: OutOfMemoryError) { fallback(); false }
    }

    private fun fallback() {
        api = null
        disabled = true
        GlassDrawable.markFallback()
        if (!failedLogged) {
            failedLogged = true
            android.util.Log.w("BiliNP-NativeUI", "native card gpu optics active=0 fallback=basic")
        }
    }

    @RequiresApi(33)
    private class Api33 {
        private val effect = RuntimeShader(SOURCE)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }
        private var source: WallpaperSurface.Frame? = null

        fun draw(canvas: Canvas, frame: WallpaperSurface.Frame, box: RectF, radius: Float, alpha: Int,
                 density: Float, x: Float, y: Float, width: Int, height: Int, scaleX: Float, scaleY: Float,
                 v: AppearanceValues) {
            if (source !== frame) {
                fun input(bitmap: android.graphics.Bitmap) = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                }
                effect.setInputShader("sceneSharp", input(frame.wallpaper))
                effect.setInputShader("sceneLow", input(frame.glass))
                source = frame
            }
            effect.setFloatUniform("box", box.left, box.top, box.width(), box.height())
            effect.setFloatUniform("windowMap", x, y, scaleX, scaleY)
            effect.setFloatUniform("mapSharp", frame.wallpaper.width.toFloat() / width, frame.wallpaper.height.toFloat() / height)
            effect.setFloatUniform("mapLow", frame.glass.width.toFloat() / width, frame.glass.height.toFloat() / height)
            effect.setFloatUniform("lens", radius, if (v.refractionOn) v.refraction * density else 0f,
                v.edge * density, .56f * (v.blur / 40f).coerceIn(0f,1f))
            effect.setFloatUniform("rim", v.rimWidth * density, v.rimBrightness * .01f, v.tint * .01f)
            paint.shader = effect
            paint.alpha = alpha
            canvas.drawRoundRect(box, radius, radius, paint)
        }
    }

    private companion object {
        @Volatile var logged = false
        @Volatile var failedLogged = false
        const val SOURCE = """
            uniform shader sceneSharp;
            uniform shader sceneLow;
            uniform float4 box;
            uniform float4 windowMap;
            uniform float2 mapSharp;
            uniform float2 mapLow;
            uniform float4 lens;
            uniform float3 rim;
            half4 main(float2 local) {
                float2 halfBox = box.zw * 0.5;
                float2 p = local - box.xy - halfBox;
                float r = min(lens.x, min(halfBox.x, halfBox.y));
                float2 q = abs(p) - halfBox + r;
                float2 outside = max(q, float2(0.0));
                float len = length(outside);
                float depth = -(min(max(q.x, q.y), 0.0) + len - r);
                float2 normal = len > 0.0001 ? sign(p) * (outside / max(len, 0.0001)) :
                    (q.x > q.y ? float2(sign(p.x), 0.0) : float2(0.0, sign(p.y)));
                float edge = lens.z > 0.0 ? 1.0 - smoothstep(0.0, max(lens.z, 0.001), depth) : 0.0;
                float2 window = windowMap.xy + local * windowMap.zw;
                float2 bent = window + normal * (edge * edge * lens.y);
                half3 sharp = sceneSharp.eval(bent * mapSharp).rgb;
                half3 low = sceneLow.eval(bent * mapLow).rgb;
                // A sharper refracted edge around a frosted center, aligned to the same wallpaper.
                half3 col = mix(sharp, low, half(lens.w * (1.0 - 0.38 * edge)));
                float ray = rim.x > 0.0 ? (1.0 - smoothstep(0.0, max(rim.x, 0.001), depth)) * rim.y : 0.0;
                col = mix(col, half3(1.0), half(rim.z * 0.42)) + half3(ray * 0.28);
                return half4(clamp(col, half3(0.0), half3(1.0)), 1.0);
            }
        """
    }
}
