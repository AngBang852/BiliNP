package com.bilipnp.app.ui.nativeui

/** Semantic colors are independent of the configurable accent. Keep the meaning explicit in text and icon too. */
internal data class ActivationPalette(val surface: Int, val text: Int, val chip: Int, val onChip: Int) {
    companion object {
        fun forState(active: Boolean, dark: Boolean): ActivationPalette = when {
            active && !dark -> ActivationPalette(0xFFC5EBD3.toInt(),0xFF103E23.toInt(),0xFF19663A.toInt(),0xFFFFFFFF.toInt())
            active -> ActivationPalette(0xFF153F2B.toInt(),0xFFBFF2CD.toInt(),0xFF98D9AC.toInt(),0xFF0C3520.toInt())
            !dark -> ActivationPalette(0xFFFBD3CE.toInt(),0xFF601C19.toInt(),0xFFA02B2A.toInt(),0xFFFFFFFF.toInt())
            else -> ActivationPalette(0xFF552524.toInt(),0xFFFFD7D0.toInt(),0xFFF4A8A1.toInt(),0xFF4F1818.toInt())
        }
    }
}
