package com.bilipnp.app.feature.roam

/**
 * 「在外部浏览器打开链接」的**纯逻辑层**（无 Android 依赖 → 可 JVM 单测）。
 *
 * ## 上游语义（逐行核对哔哩漫游 `Ih.b()` + `Q0` case11）
 *
 * `biliroaming\Ih.java` L41 注册：
 * ```
 * AbstractC0550z1.N(Instrumentation.class, "execStartActivity", new Q0(11, this));
 * ```
 * `biliroaming\Q0.java` L300-312（case 11，`XC_MethodHook` **before** 语义）：
 * ```
 * if (Tj.q().getBoolean("force_browser", false)
 *         && (component = intent.getComponent()) != null
 *         && (className = component.getClassName()) != null
 *         && className.endsWith("MWebActivity")
 *         && (data = intent.getData()) != null
 *         && (authority = data.getAuthority()) != null
 *         && !Ih.b.c(authority)) {
 *     C0232kc.a("force_browser " + data.getAuthority());
 *     Object[] objArr = methodHookParam.args;
 *     Intent intent2 = new Intent("android.intent.action.VIEW");
 *     intent2.setData(intent.getData());
 *     objArr[4] = intent2;          // ← 把要去 MWebActivity 的 Intent 换成外部 VIEW
 *     break;
 * }
 * ```
 * `biliroaming\C0301nf.java` L12-30：`Ih.b` 就是 `new C0301nf(".*bilibili\\.com|.*b23\\.tv")`，
 * 而 `c(CharSequence)` = `pattern.matcher(s).matches()` —— **全匹配**（不是 find）。
 *
 * ⇒ 上游语义一句话：**从 Activity 发起的、目标是内置浏览器 `*MWebActivity` 的跳转，
 * 只要其 URI host 不属于 B 站自家域（`*.bilibili.com` / `*.b23.tv`），
 * 就改写成 `ACTION_VIEW` 交给系统浏览器。**
 * 这条规则本身很克制：站内页面照旧走站内，只有外链才出门。
 *
 * ## 7.4.0 实测（锚点为何成立）
 * - 18 个 dex 全量字节扫描：`MWebActivity` **命中**（classes2/6/8/9/10/14），
 *   真身 = `tv.danmaku.bili.ui.webview.MWebActivity`（classes10.dex，868 处引用）；
 *   类名被 R8 保留（`tv.danmaku.bili` 段未混淆），故 `endsWith("MWebActivity")` 判定可照用；
 * - 7.4.0 自己也在用同一个判定：`com.bilibili.adcommon.router.d.f(Uri)`
 *   在 `RouteInfo.getClazz().getSimpleName()` 之后 `const-string "MWebActivity"`
 *   （classes10.dex `365488` 处）—— 说明这个后缀在 7.4.0 仍是"内置浏览器"的稳定标识；
 * - `android.app.Instrumentation#execStartActivity` 是框架公开面（Activity 启动的唯一收口），
 *   与宿主混淆无关 —— 这正是本方案"抗混淆"的根据。
 *
 * ## 与上游的两处刻意偏离（都有理由，且可测）
 * ① 上游**不看 scheme**（只判 host 非 B 站域即改写）。照抄会有一个真实故障：
 * `bilibili://video/123` 这类深链的 `authority` 是 `video`，不属于 B 站域 →
 * 会被改写成 `ACTION_VIEW` + `bilibili://` 丢给系统浏览器（外部浏览器打不开深链，变成死跳）。
 * 因此本模块加一条前置：**仅 http/https 才外置**（[isExternalScheme]）。
 * 语义收益：站外网页链接出门，深链一律保持内部处理。
 * ② `Ih.b` 的 `.*bilibili\.com` 全匹配会把 **`evilbilibili.com`** 判成站内（F13）。这里改成
 * **点边界后缀匹配**，并先剥端口（`www.bilibili.com:443` 反而比上游更符合预期地判为站内）。
 */
enum class LinkOpenAction {
    /** 改写成 `ACTION_VIEW` 交给系统浏览器。 */
    OPEN_EXTERNAL,

    /** 不动，保持内置浏览器（站内域 / 深链 / 非 web 组件 / 开关关闭）。 */
    KEEP_INTERNAL,
}

object LinkOpenPolicy {

    /** 上游 `className.endsWith("MWebActivity")` 的后缀（7.4.0 实测在位）。 */
    const val WEB_ACTIVITY_SUFFIX = "MWebActivity"

    /** 改写后使用的 Action（上游 `new Intent("android.intent.action.VIEW")`）。 */
    const val EXTERNAL_ACTION = "android.intent.action.VIEW"

    /**
     * 上游 `Ih.b` 的正则原文：`.*bilibili\.com|.*b23\.tv`。
     * 注意是**全匹配**语义（`C0301nf.c` 用 `matches()`），故 `www.bilibili.com` ✔、
     * `b23.tv` ✔，而 `www.bilibili.com.cn` ✘（**故意与上游一致**：不认识的域一律外置）。
     *
     * ⚠️ 本模块**收紧**了这一条（见 [isKeepInternalAuthority] 与文件头偏离②）：上游的
     * `.*bilibili\.com` 会把 `evilbilibili.com` 判成站内；这里改成**点边界**后缀匹配，
     * 并顺手剥掉端口（`www.bilibili.com:443` 上游会判成站外，这里判站内 —— 更符合用户预期）。
     * 常量保留原文只为对照与审计取证。
     */
    const val KEEP_INTERNAL_HOST_REGEX = ".*bilibili\\.com|.*b23\\.tv"

    private val KEEP_INTERNAL_DOMAINS: List<String> = listOf("bilibili.com", "b23.tv")

    /** 只有这两种 scheme 才允许外置（见文件头「唯一刻意偏离」）。 */
    internal val EXTERNAL_SCHEMES: Set<String> = setOf("http", "https")

    /** 目标 Activity 是否内置浏览器（上游 `className.endsWith("MWebActivity")`）。 */
    fun isWebActivity(componentClassName: String?): Boolean =
        componentClassName != null && componentClassName.endsWith(WEB_ACTIVITY_SUFFIX)

    /**
     * URI authority 是否属于 B 站自家域（上游 `Ih.b.c(authority)`）。
     *
     * 语义 = 「域本身，或它的子域」，与上游的差别只有两处、都是收紧/纠偏：
     * ① `evilbilibili.com` 这类**伪后缀**不再被判站内（点边界匹配）；
     * ② 带端口的 authority 先剥端口再判（`www.bilibili.com:443` ✔）。
     */
    fun isKeepInternalAuthority(authority: String?): Boolean {
        if (authority == null) return false
        val host = authority.substringBefore(':').trim().lowercase()
        if (host.isEmpty()) return false
        return KEEP_INTERNAL_DOMAINS.any { host == it || host.endsWith(".$it") }
    }

    /** 是否 http/https（大小写不敏感；其它 scheme —— 尤其 `bilibili://` —— 一律不外置）。 */
    fun isExternalScheme(scheme: String?): Boolean =
        scheme != null && EXTERNAL_SCHEMES.contains(scheme.lowercase())

    /**
     * 单次判定的**唯一契约**（真值表由 [LinkOpenPolicyTest] 逐格锁定）。
     *
     * 条件与上游一一对应：
     * ```
     * forceBrowserOn           ↔ Tj.q().getBoolean("force_browser", false)
     * isWebActivity(className) ↔ className.endsWith("MWebActivity")
     * authority != null        ↔ (data != null) && (authority != null)
     * !isKeepInternalAuthority ↔ !Ih.b.c(authority)
     * isExternalScheme(scheme) ↔ 本模块新增（见文件头）
     * ```
     */
    fun decide(
        forceBrowserOn: Boolean,
        componentClassName: String?,
        scheme: String?,
        authority: String?,
    ): LinkOpenAction {
        if (!forceBrowserOn) return LinkOpenAction.KEEP_INTERNAL
        if (!isWebActivity(componentClassName)) return LinkOpenAction.KEEP_INTERNAL
        if (authority == null) return LinkOpenAction.KEEP_INTERNAL
        if (!isExternalScheme(scheme)) return LinkOpenAction.KEEP_INTERNAL
        if (isKeepInternalAuthority(authority)) return LinkOpenAction.KEEP_INTERNAL
        return LinkOpenAction.OPEN_EXTERNAL
    }

    /** 逐字段可读日志（真机核对时按这一行判因果，不要猜）。 */
    fun describe(
        componentClassName: String?,
        scheme: String?,
        authority: String?,
        action: LinkOpenAction,
    ): String = "force_browser action=$action scheme=$scheme authority=$authority component=$componentClassName"
}
