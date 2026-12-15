package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.SharedPreferences

/** UI-only storage. Never mixed into the host feature/backup namespace. */
internal object UiPrefs {
    private const val SP_NAME = "bilipnp_ui"

    /** 模块自身的包名：宿主进程里要用它 `createPackageContext` 才能读到模块 SP。 */
    private const val MODULE_PKG = "com.bilipnp.app"
    private var sp: SharedPreferences? = null
    @Volatile var values = AppearanceValues()
        private set

    const val THEME_SYSTEM = "system"
    const val THEME_DARK = "dark"
    const val THEME_LIGHT = "light"
    /** 强调色：默认第一个就是 Xmark / iOS 的 `systemBlue #007aff`。 */
    val ACCENTS = XmarkTheme.ACCENT_CHOICES

    /** 圆角档位：默认 16（Xmark `--r-md`）。 */
    val RADII = listOf(10, 16, 20, 24, 28, 32)
    val FONT_SCALES = listOf("小" to 0.9f, "标准" to 1f, "大" to 1.12f)

    @Synchronized fun init(ctx: Context) {
        if (sp != null) return
        val local = ctx.applicationContext ?: ctx
        // Zygisk 模式：模块 Context 拿不到（包可见性），外观设置由 native 经 root companion
        // 读成 XML 传进来（2026-12-14）。先吃这份，读不到再走宿主本地 SP。
        val injected = com.bilipnp.app.zygisk.RuntimeEnv.uiPrefsXml
        if (injected != null && injected.isNotEmpty()) {
            val map = runCatching { parseXml(injected) }.getOrNull()
            val store = local.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            if (map != null) {
                store.edit().apply {
                    for ((k, v) in map) {
                        when (v) {
                            is String -> putString(k, v)
                            is Int -> putInt(k, v)
                            is Float -> putFloat(k, v)
                            is Boolean -> putBoolean(k, v)
                            is Long -> putLong(k, v)
                            else -> Unit
                        }
                    }
                }.commit()
            }
            sp = store
            values = AppearanceValues.fromMap(store.all)
            return
        }
        // A package context can have no Application. Use it directly, and keep the host-local
        // store as a fallback if Android denies access to the module's preferences.
        // 2026-12-15 共存版修复：注入宿主进程（RuntimeEnv.active）里 createPackageContext 可能成功，
        //   选到模块 SP 会写不进去（宿主 uid 无法写模块数据目录）→ 外观设置不生效/重启丢失。
        //   与 Prefs.init 同口径：注入宿主进程一律用宿主本地 SP。
        if (ctx.packageName != MODULE_PKG && !com.bilipnp.app.zygisk.RuntimeEnv.active) {
            val module = runCatching {
                val store = ctx.createPackageContext(MODULE_PKG, 0).getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                store to AppearanceValues.fromMap(store.all)
            }.getOrNull()
            if (module != null) {
                sp = module.first
                values = module.second
                return
            }
        }
        val store = local.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        values = AppearanceValues.fromMap(store.all)
        sp = store
    }


    /**
     * Dragging updates memory only; one disk write at gesture end.
     *
     * ★ 2026-11-08 审核修复 M-4：`values = change(values)` 是**非原子读-改-写**。
     * `WebUiHost.installJsInterface` 里的 `@JavascriptInterface.postMessage` 跑在
     * WebView 的 JavaBridge 线程上，与主线程的开关/滑杆写入并发时会互相覆盖 ——
     * 症状是"同时改两个外观项，只有一个生效"，而且不报错、下次读到的值也自洽，
     * 极难归因。加锁让 RMW 串行化（`@Synchronized` 同对象可重入，`save()` 里再进不会死锁）。
     */
    @Synchronized
    fun update(persist: Boolean = true, change: (AppearanceValues) -> AppearanceValues) {
        values = change(values).normalized()
        if (persist) save()
    }

    /** The backup coordinator commits exact selected keys; synchronise with update/save and reload the cache. */
    @Synchronized internal fun checkedBackupStore(ctx: Context): SharedPreferences { init(ctx); return checkNotNull(sp) }
    @Synchronized internal fun reloadAfterBackup() { values = AppearanceValues.fromMap(checkNotNull(sp).all) }

    @Synchronized
    fun save() {
        val editor = sp?.edit() ?: return
        values.toMap().forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Boolean -> editor.putBoolean(key, value)
            }
        }
        editor.apply()
    }

    fun reset() { values = AppearanceValues(); save() }

    /**
     * 通用 UI 数值读写（与外观设置同库，**不进**模块配置/备份）。
     *
     * 2026-12-05：给「可拖动高度的输入框」记高度用 —— 纯界面尺寸偏好，
     * 既不该写进宿主配置白名单，也不该跟着配置备份导出。
     */
    fun uiInt(key: String, def: Int): Int = sp?.getInt(key, def) ?: def

    fun putUiInt(key: String, value: Int) {
        sp?.edit()?.putInt(key, value)?.apply()
    }

    /**
     * 从备份导入外观设置（2026-10-29 用户：「备份是要备份模块本身的设置和功能页的设置」）。
     *
     * 走 [AppearanceValues.fromMap] —— 它自带 schema 迁移与值域钳制，
     * 所以旧版本备份、被手改坏的字段都能安全落地，不会把界面搞成非法值。
     *
     * @param map 备份文件里的 `appearance` 段（键形如 `theme.mode` / `radius`）
     */
    fun applyBackup(map: Map<String, Any?>) {
        if (map.isEmpty()) return
        values = AppearanceValues.fromMap(map)
        save()
    }
    /**
     * 解析模块的 `bilipnp_ui.xml`（Zygisk 模式下由 native 经 root companion 传入）。
     *
     * 只取 value 型条目：外观键全是 int/boolean/string，没有 string set。
     */
    private fun parseXml(xml: ByteArray): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        val parser = android.util.Xml.newPullParser()
        parser.setInput(java.io.ByteArrayInputStream(xml), "utf-8")
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                val name = parser.getAttributeValue(null, "name")
                val raw = parser.getAttributeValue(null, "value")
                when (parser.name) {
                    "string" -> if (name != null) out[name] = parser.nextText()
                    "int" -> if (name != null) raw?.toIntOrNull()?.let { out[name] = it }
                    "long" -> if (name != null) raw?.toLongOrNull()?.let { out[name] = it }
                    "float" -> if (name != null) raw?.toFloatOrNull()?.let { out[name] = it }
                    "boolean" -> if (name != null) out[name] = raw == "true"
                    else -> Unit
                }
            }
            event = parser.next()
        }
        return out
    }

    fun themeMode() = values.theme
    fun accentIndex() = values.accent
    /** 自定义色优先；未设置（0）时回落到预设。 */
    fun accentColor() =
        if (values.accent == XmarkTheme.ACCENT_CUSTOM_INDEX && values.customAccent != 0) values.customAccent
        else ACCENTS[values.accent.coerceIn(ACCENTS.indices)].second
    fun blurDp() = values.blur
    fun radiusDp() = values.radius
    fun glassPercent() = values.glass
    fun strokePercent() = (values.rimBrightness * 4).coerceAtMost(100)
    fun fontIndex() = FONT_SCALES.indices.minByOrNull { kotlin.math.abs(FONT_SCALES[it].second - fontScale()) } ?: 1
    fun fontScale() = values.fontPercent / 100f
    fun motionOn() = values.motion && android.animation.ValueAnimator.areAnimatorsEnabled()
    fun isDark(ctx: Context, systemDark: Boolean) = when (values.theme) {
        THEME_DARK -> true
        THEME_LIGHT -> false
        else -> systemDark
    }
    fun setThemeMode(v: String) = update { it.copy(theme = v) }
    fun setAccentIndex(v: Int) = update { it.copy(accent = v) }

    /** 自定义强调色：写色值的同时把下标切到第 12 格，两处状态永远一致。 */
    fun setCustomAccent(argb: Int) = update {
        it.copy(accent = XmarkTheme.ACCENT_CUSTOM_INDEX, customAccent = argb or 0xFF000000.toInt())
    }

    fun setBlurDp(v: Int) = update { it.copy(blur = v) }
    fun setRadiusDp(v: Int) = update { it.copy(radius = v) }
    fun setGlassPercent(v: Int) = update { it.copy(glass = v) }
    fun setStrokePercent(v: Int) = update { it.copy(rimBrightness = v / 4) }
    fun setFontIndex(v: Int) = update { it.copy(fontPercent = ((FONT_SCALES.getOrNull(v)?.second ?: 1f) * 100).toInt()) }
    fun setMotionOn(v: Boolean) = update { it.copy(motion = v) }
}
