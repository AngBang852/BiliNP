package com.bilipnp.app.ui.nativemenu

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.ui.nativeui.UiTheme

internal data class NativeColors(
    val background: Brush,
    val card: Color,
    val cardStrong: Color,
    val text: Color,
    val secondary: Color,
    val accent: Color,
    val accentText: Color,
    val divider: Color,
    val dock: Brush,
    val pill: Brush,
)

internal val LocalNativeColors = staticCompositionLocalOf {
    NativeColors(
        background = Brush.verticalGradient(listOf(Color(0xFFF5F7FB), Color(0xFFFFFFFF))),
        card = Color(0xFFFFFFFF),
        cardStrong = Color(0xFFF8FAFC),
        text = Color(0xFF111827),
        secondary = Color(0xFF64748B),
        accent = Color(0xFF007AFF),
        accentText = Color.White,
        divider = Color(0x1F64748B),
        dock = Brush.horizontalGradient(
            listOf(Color(0x66FFFFFF), Color(0x33007AFF), Color(0x66FFFFFF)),
        ),
        pill = Brush.verticalGradient(
            listOf(Color(0x99FFFFFF), Color(0x55FFFFFF)),
        ),
    )
}

@Composable
internal fun NativeMenuTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = UiTheme.isDark(ctx)
    val accent = Color(UiPrefs.accentColor())
    val colors = if (dark) {
        NativeColors(
            background = Brush.verticalGradient(listOf(Color(0xFF0D1020), Color(0xFF171A29))),
            card = Color(0xFF242B3B),
            cardStrong = Color(0xFF2C3548),
            text = Color(0xFFF4F6FF),
            secondary = Color(0xFFAFB7D0),
            accent = accent,
            accentText = Color.White,
            divider = Color(0x2EAFB7D0),
            dock = Brush.horizontalGradient(
                listOf(Color(0x33FFFFFF), accent.copy(alpha = .32f), Color(0x33FFFFFF)),
            ),
            pill = Brush.verticalGradient(
                listOf(Color(0x36FFFFFF), Color(0x14FFFFFF)),
            ),
        )
    } else {
        LocalNativeColors.current.copy(accent = accent)
    }
    CompositionLocalProvider(LocalNativeColors provides colors) {
        MaterialTheme(
            colorScheme = if (dark) darkColorScheme() else lightColorScheme(),
            typography = Typography(),
            content = content,
        )
    }
}
