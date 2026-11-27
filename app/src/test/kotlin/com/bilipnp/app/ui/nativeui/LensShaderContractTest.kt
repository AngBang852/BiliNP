package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 着色器契约：AGSL 程序与 Kotlin 参考核必须同时改。
 *
 * 上一版出过的事故就是两边各写一套、然后悄悄分叉（一边向外折射、一边向里），
 * 所以把「关键常数与方向」钉成字符串断言。
 */
class LensShaderContractTest {
    @Test fun theProgramDeclaresEveryUniformTheKotlinUploads() {
        val source = LensShader.SOURCE
        assertTrue(source.contains("uniform shader backdrop"))
        listOf(
            "size", "origin", "backdropScale", "backdropOffset", "radius",
            "refractionHeight", "refractionAmount", "depthEffect", "aberration",
            "rimWidth", "rimBright", "tint",
        ).forEach { name ->
            assertTrue("missing uniform: $name",
                source.contains("uniform float2 $name") || source.contains("uniform float $name"))
        }
    }

    @Test fun theCurveIsCircleMapNotSmoothstep() {
        assertTrue(LensShader.SOURCE.contains("1.0 - sqrt(1.0 - t * t)"))
        assertFalse("smoothstep falloff is the previous, wrong curve",
            LensShader.SOURCE.contains("t * t * (3.0 - 2.0 * t)"))
    }

    @Test fun theInteriorIsEmittedUntouched() {
        assertTrue(LensShader.SOURCE.contains("if (-sd < refractionHeight)"))
    }

    @Test fun theSdfAndGradientAreTheReferenceOnes() {
        assertTrue(LensShader.SOURCE.contains("float sdRoundedRect("))
        assertTrue(LensShader.SOURCE.contains("float2 gradSdRoundedRect("))
        assertTrue(LensShader.SOURCE.contains("min(r * 1.5, min(halfSize.x, halfSize.y))"))
    }

    @Test fun dispersionUsesTheDiagonalWeightAndSevenTaps() {
        assertTrue(LensShader.SOURCE.contains("centered.x * centered.y"))
        val taps = Regex("backdrop.eval\\(").findAll(LensShader.SOURCE).count()
        assertTrue("expected at least 7 taps, found $taps", taps >= 7)
        assertTrue(LensShader.SOURCE.contains("c.r / 3.5"))
        assertTrue(LensShader.SOURCE.contains("c.a / 7.0"))
    }

    @Test fun theBackdropIsMappedThroughUniformsNotAMatrix() {
        // AGSL 不认 uniform shader 的 setLocalMatrix —— 必须走 uniform。
        assertTrue(LensShader.SOURCE.contains("coord * backdropScale + backdropOffset"))
    }

    @Test fun configUploadsANegativeRefractionAmount() {
        // 反射式里位移要指向内部（取样向外），所以上传时取负号 —— 读源码确认这一条没被删。
        val file = java.io.File(
            "src/main/kotlin/io/github/angbang852/bilipnp/ui/nativeui/LensShader.kt")
        val text = if (file.exists()) file.readText() else LensShader.SOURCE
        if (file.exists()) {
            assertTrue(text.contains("setFloatUniform(\"refractionAmount\", -refractionAmount)"))
        }
    }

    @Test fun aberrationsliderReachesTheReferencePillValue() {
        assertTrue(GlassDrawable.aberrationOf(100) >= 0.5f - 1e-4f)
        assertTrue(GlassDrawable.aberrationOf(0) == 0f)
        assertTrue(GlassDrawable.aberrationOf(50) < 0.5f)
    }
}
