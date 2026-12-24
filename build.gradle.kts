plugins {
    id("com.android.application") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    // 2026-12-24：底栏改用官方 Compose 组件（HorizontalFloatingToolbar）。
    // 选 material3 1.4.0-alpha10 + compose 1.7.6：这是「含 Expressive FloatingToolbar
    // 且只要求 AGP 8.x / Kotlin 2.1」的最低组合（1.5.0 起要 AGP 9.1 + compileSdk 37）。
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
}
