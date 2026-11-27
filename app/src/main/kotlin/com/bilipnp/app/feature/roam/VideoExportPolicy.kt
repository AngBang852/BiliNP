package com.bilipnp.app.feature.roam

/**
 * 「导出视频」判定层（纯逻辑，无 Android 依赖，JVM 可单测）。
 *
 * ## 上游语义（哔哩漫游，逐行核对）
 * 上游键 `export_video`（清单行 248「导出视频（仅默认下载位置）」）：
 * - `Mg.java` L822-825：`findPreference("export_video")` → `setOnPreferenceClickListener(this)`
 *   ——**纯动作**：上游**没有**为它存任何布尔键，点了就执行。
 * - `Xj.java`（`extends AlertDialog.Builder`）：构造时扫
 *   `new File(activity.getExternalCacheDir(), "../download").listFiles()`，
 *   对**两级**目录（`<下载根>/<一级>/<二级>/entry.json`）逐个读 `entry.json`
 *   （`page_data.part` / `ep.index_title` / `title` / `avid` / `bvid`）构造列表项，
 *   `ListView` 多选；negative「取消」，positive「导出」= `F5(3, this, mg)`。
 * - `F5.java` default 分支（L67-76）：`Xj.c = ((Xj) this.b).b`（把勾选集合塞进静态字段，供
 *   结果回调读取）→ `mg.startActivityForResult(Intent.createChooser(new Intent(
 *   "android.intent.action.OPEN_DOCUMENT_TREE"), "导出视频"), 4)`；`ActivityNotFoundException`
 *   → 提示「请安装文件管理器」。
 * - `Mg.java` `onActivityResult` case 4（L716-741）：`Object r2 = Xj.c; Xj.c = E7.b;`
 *   （取出后**立刻复位**成空集合单例）→ `data = intent.getData()`；
 *   `if (i2 == 0 || data == null) return;`（取消就放弃）→
 *   `DocumentsContract.getTreeDocumentId(data)`（`isDocumentUri` 时改用 `getDocumentId`）→
 *   `buildDocumentUriUsingTree` → 对每个勾选项 `Tj.i(tree, file4.getParentFile().getName())`
 *   （在目标树里建**同名文件夹**；名字取二级目录的**父目录名**）→ `Tj.g(new Se(file4), 目标)`（递归拷贝）
 *   → 成功提示「导出成功」，异常提示 `e3.getMessage()`。
 * ⇒ 上游语义 = 「设置页动作：列出本机已下载的视频 → 勾选 → 选一个 SAF 目标目录 → 把每个视频
 *    （按一级目录名分组）拷进去」。**与宿主源码无关，是设置页自己的功能**。
 *
 * ## 为什么本模块也要钩一下
 * 上游的 result 回调写在它自己的 `PreferenceFragment` 里（`Mg.onActivityResult`），
 * 本模块没有这一段宿主源码可改，因此结果回调改由
 * [VideoExportFeature] 钩框架 `Activity#onActivityResult` 拿（site33，随 roam 功能装载即装）。
 * 这个钩子**只在用户点过设置页那一行之后才有可观察行为**：判据除了请求码
 * （[PICK_REQUEST]，上游用 4，我们用一个大得多、宿主不会用的值），还必须存在本次勾选
 * （只有点过那一行才会有）—— 两条同时满足才消费回调，否则原样放行。
 *
 * ## 刻意偏离（有理由，且被单测锁定）
 * 1. **下载根目录多候选**：上游只认 `getExternalCacheDir()/../download`；本模块再补
 *    `getExternalFilesDir(null)/../download`、`.../download`、内部 `filesDir/download` 三条，
 *    取第一个"确实存在且非空"的（不同 Android 版本/机型上这几个路径解析结果并不一致）。
 * 2. **请求码不复用上游的 4**：4 是宿主自己也常用的短码，撞上就会在别人的回调里干活。
 * 3. **文件类型→MIME 映射**：SAF 建文件必须给 MIME，上游那套自研的 DocumentFile 里有自己的映射，
 *    本模块用 [mimeOf] 明写（不认识的一律 `application/octet-stream`，交给系统按扩展名猜）。
 * 4. **勾选为空 → 不启动选择器**：上游允许"一个都不选就点导出"，结果只是白开一次文件选择器。
 * 5. **拷贝在后台线程**：上游在 result 回调（主线程）里同步递归拷贝，大文件会把界面卡住。
 * 6. **不新增配置键**：上游这一项没有键（纯动作），本模块照旧不加 —— 那一行是**动作行**，
 *    点了就走；唯一的装钩点在装载时就位，用户不点它就没有任何可观察行为。
 */
internal enum class ExportStart {
    /** 目录与条目都拿到了 → 弹勾选对话框。 */
    PICK_TREE,

    /** 找不到下载根目录。 */
    NO_SOURCE,

    /** 目录在，但里面一个可导出的视频都没有。 */
    NO_ITEM,
}

internal enum class ExportResult {
    /** 开始拷贝。 */
    COPY,

    /** 用户取消 / 没拿到目录。 */
    CANCEL,

    /** 不是我们发起的请求（一律放行，什么都不做）。 */
    UNRELATED,
}

internal object VideoExportPolicy {

    // ---------------------------------------------------------------- 上游锚点常量

    /** 下载根目录名（上游 `../download` 的最后一段）。 */
    internal const val SOURCE_DIR = "download"

    /**
     * 「上一级目录里的 `download`」（偏离 1）。上游只认 `getExternalCacheDir()` 的上一级；
     * 本模块把同一个相对路径套在**两个基目录**上（外部缓存目录 / 外部私有目录），
     * 所以只需要一个常量 —— F18：此前写成 `SOURCE_RELATIVE_FROM_CACHE` 与 `SOURCE_RELATIVE_FROM_FILES`
     * 两个同值常量，是纯冗余（当时日志里的 "4 candidates" 倒是对的，候选确实有四个位置）。
     */
    internal const val SOURCE_RELATIVE_UP = "../download"

    /** 元数据文件名（7.4.0 仍在用：classes6/classes9.dex 里都能扫到，见审计文档）。 */
    internal const val ENTRY_FILE = "entry.json"

    /** 上游 chooser 标题原文（`F5.java` L71）。 */
    internal const val CHOOSER_TITLE = "导出视频"

    /** 上游对话框标题栏（`Xj` 的 positive 按钮文案）。 */
    internal const val BUTTON_EXPORT = "导出"
    internal const val BUTTON_CANCEL = "取消"

    /** SAF 请求码（偏离 2：上游用 4）。 */
    internal const val PICK_REQUEST = 0x4E56

    /**
     * 勾选结果的保鲜期（F5）。`pendingDirs` 是**进程级静态状态**：用户点了「导出」、文件选择器已打开，
     * 但进程被系统杀掉/用户长时间不回来时，这份勾选会一直挂在静态字段上；等到某次恰好命中
     * [ownsRequest] 的 `onActivityResult`（比如系统"最近使用"里重新拉起同一个请求码）就会拿旧勾选去拷贝。
     * 五分钟足够正常人挑目录，超时即视为作废。
     */
    internal const val PENDING_TTL_MS = 5 * 60_000L

    /** 目录名上限（SAF 与部分文件系统都不喜欢超长名）。 */
    internal const val MAX_FOLDER_NAME = 64

    /** 目录名兜底（取不到父目录名时用）。 */
    internal const val FALLBACK_FOLDER = "bili-download"

    /** 拷贝子目录深度上限（正常下载目录只有一层文件）。 */
    internal const val MAX_COPY_DEPTH = 4

    /** 列表项标签上限。 */
    internal const val MAX_LABEL = 60

    // ---------------------------------------------------------------- 用户可见文案

    internal const val MSG_EXPORTING = "正在导出…"
    internal const val MSG_SUCCESS = "导出成功"
    internal const val MSG_CANCELED = "已取消导出"
    internal const val MSG_NO_SOURCE = "未找到下载目录：请先在哔哩哔哩里下载至少一个视频"
    internal const val MSG_NO_ITEM = "下载目录里没有可导出的内容"
    internal const val MSG_NO_SELECTION = "请先勾选要导出的视频"
    internal const val MSG_NO_FILE_MANAGER = "请安装文件管理器"
    internal const val MSG_FAILED = "导出失败："
    internal const val MSG_DIALOG_FAILED = "打开导出列表失败："

    /** 收结果的钩子没挂上（框架拒绝/宿主未重启）：宁可提前说清，也不要让用户选完目录没反应。 */
    internal const val MSG_NOT_READY = "导出组件未就绪：请重启哔哩哔哩后再试"

    /** 设置页动作行说明。 */
    internal fun summary(): String =
        "列出本机已下载的视频，勾选后导出到你选择的位置（需要先下载过视频）"

    /**
     * 拷贝结果文案（F7：初版只要流程走到底就报 [MSG_SUCCESS]，`copied == 0` 时那就是谎话 ——
     * 目标目录被撤权、全撞名、全写失败都会走到这一句）。
     *
     * @param copied 成功写入的文件数
     * @param failed 目标侧拒绝 / 写入抛异常的文件数
     */
    internal fun exportSummary(copied: Int, failed: Int): String = when {
        copied > 0 && failed == 0 -> "$MSG_SUCCESS（$copied 个文件）"
        copied > 0 -> "$MSG_SUCCESS（$copied 个文件），$failed 个跳过"
        else -> "${MSG_FAILED}没有任何文件写入成功（$failed 个失败）"
    }

    // ---------------------------------------------------------------- 判定

    /** 请求码是不是我们发起的（[VideoExportFeature] 的钩子唯一的判据）。 */
    internal fun ownsRequest(requestCode: Int): Boolean = requestCode == PICK_REQUEST

    /**
     * 从二级目录的路径里取**父目录名**（上游 `file4.getParentFile().getName()`）。
     * 路径段不足两段、或父段为空 → null（调用方回落 [FALLBACK_FOLDER]）。
     */
    internal fun parentFolderName(path: String?): String? {
        val parts = path?.split('/', '\\')?.filter { it.isNotBlank() } ?: return null
        if (parts.size < 2) return null
        return parts[parts.size - 2].takeIf { it.isNotBlank() }
    }

    /** 目录名净化：非法字符换 `_`，去掉首尾的 `.`/空格，空则 [FALLBACK_FOLDER]，超长截断。 */
    internal fun sanitizeFolderName(raw: String?): String {
        val cleaned = raw.orEmpty()
            .trim()
            .map { if (it in ILLEGAL_CHARS || it.isISOControl()) '_' else it }
            .joinToString("")
            .trim('.', ' ', '_')
        if (cleaned.isEmpty()) return FALLBACK_FOLDER
        return cleaned.take(MAX_FOLDER_NAME)
    }

    /** 文件名 → SAF 用的 MIME（偏离 3）。 */
    internal fun mimeOf(fileName: String?): String {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return when (ext) {
            "mp4", "m4s", "m4v" -> "video/mp4"
            "flv" -> "video/x-flv"
            "mkv" -> "video/x-matroska"
            "ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "txt", "log" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    /** 是否拷贝这个文件（只挡掉目录项伪名与带分隔符的名字）。 */
    internal fun isCopyable(fileName: String?): Boolean {
        val name = fileName.orEmpty()
        if (name.isBlank()) return false
        if (name == "." || name == "..") return false
        return !name.contains('/') && !name.contains('\\')
    }

    /** 点这一行时能不能开始（[ExportStart]）。 */
    internal fun startRoute(sourceDirFound: Boolean, itemCount: Int): ExportStart = when {
        !sourceDirFound -> ExportStart.NO_SOURCE
        itemCount <= 0 -> ExportStart.NO_ITEM
        else -> ExportStart.PICK_TREE
    }

    /**
     * 拿到 SAF 结果之后怎么走。
     *
     * 注意 [ExportResult.UNRELATED] 不在这里出现 —— 它由调用方先用 [ownsRequest] 判掉
     * （请求码不是我们的，连这一步都不该走到）。勾选为空按取消处理：正常流程里
     * 空勾选根本不会启动选择器（偏离 4），这条只是双保险。
     */
    internal fun resultRoute(
        resultOk: Boolean,
        treeUriPresent: Boolean,
        selectionCount: Int,
    ): ExportResult = when {
        selectionCount <= 0 -> ExportResult.CANCEL
        !resultOk || !treeUriPresent -> ExportResult.CANCEL
        else -> ExportResult.COPY
    }

    /** 日志用描述：只记路由与数量，不记用户路径（与复制治理/图片保存同一纪律）。 */
    internal fun describe(route: ExportResult, selectionCount: Int): String =
        "route=$route items=$selectionCount"

    /** 目录名/文件名里必须换掉的字符。 */
    private val ILLEGAL_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000')
}
