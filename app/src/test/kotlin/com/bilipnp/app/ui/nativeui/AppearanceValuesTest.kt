package com.bilipnp.app.ui.nativeui

import org.junit.Assert.*
import org.junit.Test

class AppearanceValuesTest {
    @Test fun emptyStorageHasReferenceDefaults() {
        val v = AppearanceValues.fromMap(emptyMap<String, Any>())
        assertEquals(1, v.background)
        // ★ 2026-10-30：blur 默认值对齐上游滑杆 18（schema 4 起），此前是 4。
        assertEquals(18, v.blur)
        assertEquals(26, v.refraction)
        assertEquals(34, v.edge)
        assertEquals(4, v.rimWidth)
        assertEquals(15, v.rimBrightness)
        assertEquals(0, v.tint)
        assertEquals(60, v.aberration)
    }
    @Test fun untouchedSchemaTwoOpticsFollowTheReference() {
        // schema 2 写过、用户从没动过滑杆 ⇒ 一律迁到当前默认值（blur 18 / 26 / 34 / 4 / 15 / 0）。
        val legacy = AppearanceValues().toMap().toMutableMap().apply {
            this["schema"] = 2
            this["blur"] = 9; this["refraction"] = 32; this["edge"] = 22
            this["rim.width"] = 2; this["rim.brightness"] = 10; this["tint"] = 4
        }
        val v = AppearanceValues.fromMap(legacy)
        assertEquals(18, v.blur); assertEquals(26, v.refraction); assertEquals(34, v.edge)
        assertEquals(4, v.rimWidth); assertEquals(15, v.rimBrightness); assertEquals(0, v.tint)
    }
    @Test fun customisedSchemaTwoOpticsAreKept() {
        val legacy = mapOf("schema" to 2, "refraction" to 45, "edge" to 22, "rim.width" to 7)
        val v = AppearanceValues.fromMap(legacy)
        assertEquals(45, v.refraction)
        assertEquals(34, v.edge)
        assertEquals(7, v.rimWidth)
    }
    @Test fun currentSchemaKeepsEveryOpticsValue() {
        val stored = AppearanceValues(refraction = 32, edge = 22, tint = 4).toMap()
        // ★ SCHEMA 已升到 4（blur 默认对齐上游 18）。断言跟着常量走，别再写死数字。
        assertEquals(AppearanceValues.SCHEMA, stored["schema"])
        val v = AppearanceValues.fromMap(stored)
        assertEquals(32, v.refraction); assertEquals(22, v.edge); assertEquals(4, v.tint)
    }
    @Test fun everyValueRoundTrips() {
        val a = AppearanceValues(theme = "dark", background = 8, fontPercent = 137,
            backgroundX = 13, backgroundY = 79, density = 126, refractionOn = false)
        assertEquals(a, AppearanceValues.fromMap(a.toMap()))
    }
    @Test fun legacyFontMigratesWithoutDiscardingThemeOrMaterial() {
        val v = AppearanceValues.fromMap(mapOf("font" to 2, "theme.mode" to "dark", "glass" to 45, "blur" to 8))
        assertEquals(112, v.fontPercent); assertEquals("dark", v.theme)
        assertEquals(45, v.glass); assertEquals(8, v.blur)
    }
    @Test fun explicitNewFontWinsOverLegacy() {
        assertEquals(120, AppearanceValues.fromMap(mapOf("font" to 0, "font.percent" to 120)).fontPercent)
    }
    @Test fun malformedStorageUsesPerFieldDefaults() {
        val v = AppearanceValues.fromMap(mapOf("blur" to "bad", "motion" to 2, "background" to true, "theme.mode" to 9))
        assertEquals(AppearanceValues(), v)
    }
    @Test fun valuesAreClampedOnReadAndWrite() {
        val v = AppearanceValues(background = 500, blur = -2, refraction = 1000, edge = -1,
            rimWidth = 100, rimBrightness = -9, glass = 999, radius = 0, theme = "bad",
            fontPercent = 1000, density = 1, backgroundZoom = 0, saturation = 999).normalized()
        assertEquals(8, v.background); assertEquals(0, v.blur); assertEquals(60, v.refraction)
        assertEquals(0, v.edge); assertEquals(20, v.rimWidth); assertEquals(0, v.rimBrightness)
        assertEquals(100, v.glass); assertEquals(10, v.radius); assertEquals("light", v.theme)
        assertEquals(140, v.fontPercent); assertEquals(80, v.density)
        assertEquals(100, v.backgroundZoom); assertEquals(180, v.saturation)
    }
    @Test fun materialPresetsKeepWallpaperTypographyAndCrop() {
        val base = AppearanceValues(background = 7, backgroundX = 21, backgroundY = 70, fontPercent = 130, density = 120)
        for (name in listOf("clear", "frost", "plain")) {
            val v = base.preset(name)
            assertEquals(7, v.background); assertEquals(21, v.backgroundX)
            assertEquals(70, v.backgroundY); assertEquals(130, v.fontPercent); assertEquals(120, v.density)
        }
    }
    @Test fun solidPresetDisablesOpticalWork() {
        val v = AppearanceValues().preset("plain")
        assertFalse(v.refractionOn); assertEquals(0, v.blur); assertEquals(0, v.refraction)
        assertTrue(v.glass > 90)
    }
    @Test fun normalizationIsIdempotent() {
        val v = AppearanceValues(blur = -1, fontPercent = 200).normalized()
        assertEquals(v, v.normalized())
    }
}
