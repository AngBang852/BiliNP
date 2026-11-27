package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ActivationPaletteTest {
    private fun luminance(c:Int):Double { fun ch(v:Int):Double { val x=(v and 255)/255.0; return if(x<=.04045)x/12.92 else ((x+.055)/1.055).pow(2.4) }
        return .2126*ch(c ushr 16)+.7152*ch(c ushr 8)+.0722*ch(c) }
    private fun contrast(a:Int,b:Int):Double{val x=luminance(a);val y=luminance(b);return (maxOf(x,y)+.05)/(minOf(x,y)+.05)}
    @Test fun greenAndRedCarryStateInBothThemes(){for(dark in listOf(false,true)){val a=ActivationPalette.forState(true,dark).surface;val n=ActivationPalette.forState(false,dark).surface
        assertTrue((a ushr 8 and 255)>(a ushr 16 and 255));assertTrue((n ushr 16 and 255)>(n ushr 8 and 255))}}
    @Test fun labelsAndBadgesHaveReadableContrast(){for(dark in listOf(false,true))for(active in listOf(false,true)){val p=ActivationPalette.forState(active,dark);assertTrue(contrast(p.text,p.surface)>=4.5);assertTrue(contrast(p.onChip,p.chip)>=4.5)}}
}
