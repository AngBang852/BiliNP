package com.bilipnp.app.zygisk

/**
 * Zygisk 模式的运行时环境（native → Kotlin 的交接点）。
 *
 * 只在 Zygisk 注入时非空；LSPosed 模式下 [active] 恒为 false，
 * 所有相关代码路径都不会被执行（[ZygiskEntry] 也不会被实例化）。
 */
object RuntimeEnv {

    @Volatile
    var processName: String = ""
        private set

    @Volatile
    var dataDir: String = ""
        private set

    /** 宿主私有目录里的模块 APK 副本（DexKit 的 .so 从这里解）。 */
    @Volatile
    var moduleApkPath: String = ""
        private set

    /** 模块自己的 InMemoryDexClassLoader（父加载器是系统 CL）。 */
    @Volatile
    var moduleClassLoader: ClassLoader? = null
        private set

    /**
     * 当前宿主包名（共存版/改名包时是实际 applicationId，如 tv.danmaku.bil2）。
     * 非补丁模式保持默认值 HOST_PACKAGE。
     */
    @Volatile
    var hostPackage: String = "tv.danmaku.bili"

    /** 模块 App 的 SharedPreferences XML（native 在 pre 阶段经 root companion 读到的）。 */
    @Volatile
    var prefsXml: ByteArray? = null
        private set

    /** 模块 App 的外观设置 XML（`bilipnp_ui.xml`）。 */
    @Volatile
    var uiPrefsXml: ByteArray? = null
        private set

    val active: Boolean get() = moduleApkPath.isNotEmpty()

    fun bind(
        processName: String,
        dataDir: String,
        apkPath: String,
        loader: ClassLoader,
        prefs: ByteArray?,
        uiPrefs: ByteArray?,
    ) {
        this.processName = processName
        this.dataDir = dataDir
        this.moduleApkPath = apkPath
        this.moduleClassLoader = loader
        this.prefsXml = prefs
        this.uiPrefsXml = uiPrefs
    }
}