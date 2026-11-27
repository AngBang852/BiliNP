package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.widget.Toast
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import java.io.File
import java.util.concurrent.Executors

/**
 * 「导出视频」的动作层（对齐上游 `Mg` L822 的 `export_video` 动作 + `Xj` 对话框 + `Mg.onActivityResult` case 4）。
 *
 * 流程（与上游一一对应）：
 * 1. 找下载根目录（候选四条，见 [VideoExportPolicy] 偏离 1）；
 * 2. 两级扫描，读二级目录的 `entry.json` 凑列表项（上游 `Xj` 构造器）；
 * 3. 多选对话框 →「导出」（上游 `Xj` + `F5` case3）；
 * 4. `ACTION_OPEN_DOCUMENT_TREE` chooser，请求码 [VideoExportPolicy.PICK_REQUEST]（上游用 4）；
 * 5. 结果回调里把每个勾选项的二级目录内容拷进"以一级目录名命名"的目标文件夹（上游 `Mg` case 4）。
 *
 * 与上游的差别都在 [VideoExportPolicy] 文件头记过；这里额外做两件上游没做的事：
 * **拷贝搬到后台线程**（上游在 result 回调里同步递归拷，大文件卡界面），
 * **结果回调改成钩框架 `Activity#onActivityResult`**（上游写在自己的 Fragment 里，我们没有那段源码；
 * 见 [VideoExportFeature]，只在用户点过这一行之后才装钩）。
 */
internal object VideoExportAction {

    /** 一个可导出的下载项：元数据 + 它所在的二级目录。 */
    internal data class ExportItem(val entry: ExportEntry, val pageDir: File)

    /** 本次勾选的二级目录（上游 `Xj.c` 的等价物；拿到结果后立刻清空）。 */
    private var pendingDirs: List<File> = emptyList()

    /** 勾选写入时刻（`SystemClock.elapsedRealtime()`，F5）。0 = 没有待处理勾选。 */
    private var pendingAt: Long = 0L

    private val main = Handler(Looper.getMainLooper())

    /**
     * 扫描下载目录用的后台线程（F6）。此前 `resolveSourceRoot` + `scan` 直接跑在设置页点击事件的主线程上，
     * 与文件头「拷贝搬到后台线程」的说法自相矛盾：下载目录里几百个二级目录 + 每个 `entry.json` 的
     * `readText()` 足够让设置页卡住甚至 ANR。单线程就够（一次点击一个任务），用完不需要关闭。
     */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bilipnp-export-scan").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------ 入口

    /** 设置页动作行的点击入口（在宿主进程里跑，才有权读宿主的下载目录）。 */
    fun start(ctx: Context) {
        val activity = asActivity(ctx) ?: ctx as? Activity ?: run {
            Logger.w("roam", "export_video: no activity in context chain")
            return
        }
        // F6：找目录 + 扫描全部下后台线程，回主线程再弹列表。
        worker.execute {
            val root = runCatching { resolveSourceRoot(activity) }.getOrNull()
            val items = root?.let { r ->
                runCatching { scan(r) }.getOrElse {
                    Logger.w("roam", "export_video scan failed: ${it.javaClass.simpleName}")
                    emptyList()
                }
            }.orEmpty()
            main.post { onScanned(activity, root != null, items) }
        }
    }

    /** 扫描回主线程后的分派（与上游 `Xj` 的三种走向一一对应）。 */
    private fun onScanned(activity: Activity, sourceFound: Boolean, items: List<ExportItem>) {
        when (VideoExportPolicy.startRoute(sourceFound, items.size)) {
            ExportStart.NO_SOURCE -> toast(activity, VideoExportPolicy.MSG_NO_SOURCE)
            ExportStart.NO_ITEM -> toast(activity, VideoExportPolicy.MSG_NO_ITEM)
            ExportStart.PICK_TREE -> {
                // 收 SAF 结果的钩子在模块装载时就已经挂好（site33）；这里只做前置检查：
                // 钩子没挂上就别让用户走完"选目录"再被静默吞掉。
                if (!VideoExportFeature.isArmed()) {
                    Logger.w("roam", "export_video hook not armed (restart host to retry)")
                    toast(activity, VideoExportPolicy.MSG_NOT_READY)
                    return
                }
                showPickerDialog(activity, items)
            }
        }
    }

    // ------------------------------------------------------------------ 结果回调（由 Activity#onActivityResult 钩子调用）

    /**
     * 处理 SAF 结果。返回 true = 这个请求归我们管（哪怕什么都没做）。
     *
     * 勾选项在**取出的同时**清空（上游 `Object r2 = Xj.c; Xj.c = E7.b;` 同一姿势），
     * 免得同一个结果被处理两次。
     */
    fun handleResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        // 三个条件**同时**满足才算我们的：请求码是我们的、本次确实有待处理的勾选、且勾选没过期。
        // 第二条是真正的判据 —— 只有点过设置页那一行才会有值，光靠请求码会在别人的回调里干活。
        // 第三条见 [VideoExportPolicy.PENDING_TTL_MS]（F5：进程级静态勾选 + 进程被杀 / 用户长时间不回来）。
        if (pendingDirs.isEmpty() || !VideoExportPolicy.ownsRequest(requestCode)) return false
        val expired = SystemClock.elapsedRealtime() - pendingAt > VideoExportPolicy.PENDING_TTL_MS
        val selection = pendingDirs
        pendingDirs = emptyList()
        pendingAt = 0L
        if (expired) {
            Logger.w("roam", "export_video pending selection expired (${selection.size} dir(s) dropped)")
            return false
        }
        val target = data?.data
        return when (
            VideoExportPolicy.resultRoute(
                resultOk = resultCode == Activity.RESULT_OK,
                treeUriPresent = target != null,
                selectionCount = selection.size,
            )
        ) {
            ExportResult.COPY -> {
                Logger.d("roam", VideoExportPolicy.describe(ExportResult.COPY, selection.size))
                toast(activity, VideoExportPolicy.MSG_EXPORTING)
                startCopy(activity, target!!, selection)
                true
            }

            ExportResult.CANCEL -> {
                Logger.d("roam", VideoExportPolicy.describe(ExportResult.CANCEL, selection.size))
                toast(activity, VideoExportPolicy.MSG_CANCELED)
                true
            }

            // resultRoute 不会返回它（请求码在前两行已判过），保留分支只是为了穷尽枚举。
            ExportResult.UNRELATED -> false
        }
    }

    // ------------------------------------------------------------------ 扫描下载目录

    /**
     * 下载根目录的候选（偏离 1）。上游只认 `getExternalCacheDir()/../download`；
     * 这里按顺序试四条，取第一个**确实存在且非空**的。
     */
    private fun resolveSourceRoot(activity: Activity): File? {
        val candidates = ArrayList<File>(4)
        activity.getExternalCacheDir()?.let {
            candidates += File(it, VideoExportPolicy.SOURCE_RELATIVE_UP)
        }
        activity.getExternalFilesDir(null)?.let {
            candidates += File(it, VideoExportPolicy.SOURCE_RELATIVE_UP)
            candidates += File(it, VideoExportPolicy.SOURCE_DIR)
        }
        candidates += File(activity.filesDir, VideoExportPolicy.SOURCE_DIR)
        for (c in candidates) {
            val children = runCatching { c.listFiles() }.getOrNull()
            if (c.isDirectory && !children.isNullOrEmpty()) {
                Logger.d("roam", "export_video source root: ${c.absolutePath}")
                return c
            }
        }
        Logger.w("roam", "export_video source root not found (${candidates.size} candidates)")
        return null
    }

    /** 两级扫描（上游 `Xj` 构造器同一形状）：`<根>/<一级>/<二级>/entry.json`。 */
    private fun scan(root: File): List<ExportItem> {
        val out = ArrayList<ExportItem>()
        for (level1 in root.listFiles().orEmpty().sortedBy { it.name }) {
            if (!level1.isDirectory) continue
            for (level2 in level1.listFiles().orEmpty().sortedBy { it.name }) {
                if (!level2.isDirectory) continue
                val entryFile = File(level2, VideoExportPolicy.ENTRY_FILE)
                if (!entryFile.isFile) continue
                val json = runCatching { entryFile.readText() }.getOrNull()
                val entry = VideoExportCatalog.parseEntry(json, level1.name) ?: continue
                out += ExportItem(entry, level2)
            }
        }
        Logger.i("roam", "export_video scan: ${out.size} item(s) under ${root.name}")
        return out
    }

    // ------------------------------------------------------------------ 对话框 +选择器

    private fun showPickerDialog(activity: Activity, items: List<ExportItem>) {
        main.post {
            runCatching {
                val labels = items.mapIndexed { i, it -> VideoExportCatalog.label(i + 1, it.entry) }
                val checked = BooleanArray(items.size)
                AlertDialog.Builder(activity, dialogThemeOf(activity))
                    .setTitle("${VideoExportPolicy.CHOOSER_TITLE}（共 ${items.size} 项）")
                    .setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton(VideoExportPolicy.BUTTON_EXPORT) { _, _ ->
                        if (checked.none { it }) {
                            // 偏离 4：空勾选不启动选择器（上游会白开一次文件选择器）。
                            toast(activity, VideoExportPolicy.MSG_NO_SELECTION)
                            return@setPositiveButton
                        }
                        pendingDirs = items.filterIndexed { i, _ -> checked[i] }.map { it.pageDir }
                        pendingAt = SystemClock.elapsedRealtime()
                        launchPicker(activity)
                    }
                    .setNegativeButton(VideoExportPolicy.BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "export_video dialog failed: ${it.javaClass.simpleName}")
                toast(activity, VideoExportPolicy.MSG_DIALOG_FAILED + it.javaClass.simpleName)
            }
        }
    }

    private fun launchPicker(activity: Activity) {
        val intent = Intent.createChooser(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),
            VideoExportPolicy.CHOOSER_TITLE,
        )
        try {
            activity.startActivityForResult(intent, VideoExportPolicy.PICK_REQUEST)
        } catch (e: ActivityNotFoundException) {
            // 上游原文：C0232kc.e(14, "请安装文件管理器")
            Logger.w("roam", "export_video no document picker: ${e.javaClass.simpleName}")
            pendingDirs = emptyList()
            toast(activity, VideoExportPolicy.MSG_NO_FILE_MANAGER)
        }
    }

    // ------------------------------------------------------------------ 拷贝（后台线程）

    private fun startCopy(activity: Activity, treeUri: Uri, dirs: List<File>) {
        val resolver = activity.contentResolver
        Thread {
            val message = runCatching { copyAll(resolver, treeUri, dirs) }
                .getOrElse {
                    Logger.w("roam", "export_video copy failed: ${it.javaClass.simpleName}: ${it.message}")
                    VideoExportPolicy.MSG_FAILED + (it.message ?: it.javaClass.simpleName)
                }
            main.post { toast(activity, message) }
        }.start()
    }

    /**
     * 逐个勾选目录拷贝，返回**给用户看的**结果文案（F7：不再无条件报「导出成功」）。
     */
    private fun copyAll(resolver: ContentResolver, treeUri: Uri, dirs: List<File>): String {
        val rootId = documentsRootId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        var copied = 0
        var failed = 0
        for (pageDir in dirs) {
            val folder = VideoExportPolicy.sanitizeFolderName(
                VideoExportPolicy.parentFolderName(pageDir.path) ?: VideoExportPolicy.FALLBACK_FOLDER,
            )
            val target = findChild(resolver, treeUri, rootUri, folder)
                ?: DocumentsContract.createDocument(
                    resolver,
                    rootUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    folder,
                )
            if (target == null) {
                Logger.w("roam", "export_video target folder unavailable: $folder")
                failed++
                continue
            }
            val (ok, bad) = copyDir(resolver, treeUri, target, pageDir, 0)
            copied += ok
            failed += bad
        }
        Logger.i("roam", "export_video done: $copied file(s) copied, $failed skipped, ${dirs.size} folder(s)")
        return VideoExportPolicy.exportSummary(copied, failed)
    }

    /**
     * 递归把源目录内容写进目标文档树；返回 (写入成功数, 跳过数)。
     *
     * F8：文件与目录**一视同仁**先 `findChild` 复用同名节点 —— 此前只有目录复用，
     * 文件直接 `createDocument`，于是重复导出同一个视频会在目标里堆出 `xxx (1).mp4` 的副本，
     * 这与 [findChild] 自己 KDoc 里写的「同名就复用，不建副本」自相矛盾。
     */
    private fun copyDir(
        resolver: ContentResolver,
        treeUri: Uri,
        destUri: Uri,
        src: File,
        depth: Int,
    ): Pair<Int, Int> {
        if (depth > VideoExportPolicy.MAX_COPY_DEPTH) return 0 to 0
        var copied = 0
        var failed = 0
        for (child in src.listFiles().orEmpty()) {
            if (!VideoExportPolicy.isCopyable(child.name)) continue
            if (child.isDirectory) {
                val sub = findChild(resolver, treeUri, destUri, child.name)
                    ?: DocumentsContract.createDocument(
                        resolver,
                        destUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        child.name,
                    )
                if (sub == null) {
                    failed++
                    continue
                }
                val (ok, bad) = copyDir(resolver, treeUri, sub, child, depth + 1)
                copied += ok
                failed += bad
                continue
            }
            val target = findChild(resolver, treeUri, destUri, child.name)
                ?: DocumentsContract.createDocument(
                    resolver,
                    destUri,
                    VideoExportPolicy.mimeOf(child.name),
                    child.name,
                )
            if (target == null) {
                failed++
                continue
            }
            val ok = runCatching {
                resolver.openOutputStream(target)?.use { out ->
                    child.inputStream().use { input -> input.copyTo(out) }
                } != null
            }.getOrDefault(false)
            if (ok) copied++ else failed++
        }
        return copied to failed
    }

    private fun documentsRootId(treeUri: Uri): String =
        DocumentsContract.getTreeDocumentId(treeUri)

    /** 在 [parent] 下按显示名找已存在的子项（上游 `Tj.i` 的等价物：同名就复用，不建副本）。 */
    private fun findChild(
        resolver: ContentResolver,
        treeUri: Uri,
        parent: Uri,
        displayName: String,
    ): Uri? {
        val parentId = runCatching { DocumentsContract.getDocumentId(parent) }.getOrNull() ?: return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        return runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (displayName == c.getString(1)) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                    }
                }
                null
            }
        }.getOrNull()
    }

    // ------------------------------------------------------------------ 杂项

    /** 沿 `ContextWrapper` 链找 Activity（与复制治理/图片保存同一套做法）。 */
    private fun asActivity(ctx: Context?): Activity? {
        var c = ctx
        var guard = 0
        while (c != null && guard++ < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun toast(ctx: Context, msg: String) {
        main.post {
            runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
        }
    }
}
