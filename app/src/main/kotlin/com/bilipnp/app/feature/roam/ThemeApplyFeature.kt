package com.bilipnp.app.feature.roam

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 主题实际应用（2026-11-08）。
 *
 * 只把皮肤 JSON 存进配置是**不会生效**的。 `applyCustomTheme` 的真实链路：
 * ```
 * user_equip.package_url → 下载皮肤包 zip → 解压到 files/garb/<mid>/<id>/<ver>
 * → convertToGarb（资源路径换成本地 file://）→ 写 garb.conf → 发 garb.GARB_CHANGE 广播
 * ```
 * 本文件照这条做。
 */
internal object ThemeApplyFeature {

    private const val TAG = "roam.theme_apply"
    private const val TIMEOUT_MS = 20000

    /** 单条目解压上限（装扮包里的动图/视频最大几 MB，32MB 足够）。 */
    private const val MAX_UNZIP_ENTRY_BYTES = 32L * 1024 * 1024

    /** 单个包解压总量上限（防 zip bomb 把 /data 写满）。 */
    private const val MAX_UNZIP_TOTAL_BYTES = 256L * 1024 * 1024

    /** 主题包下载上限：与解压总量上限对齐，避免下载阶段先把磁盘/内存打满。 */
    private const val MAX_DOWNLOAD_BYTES = 256L * 1024 * 1024

    /** 单张装扮资源图下载上限。 */
    private const val MAX_PROP_BYTES = 32L * 1024 * 1024

    /** 我们自己那份 garb JSON（宿主会覆盖磁盘上的 garb.conf，所以必须另存一份）。 */
    internal const val K_ROAM_THEME_GARB = "roam.theme_garb"

    /**
     * 当前生效主题名。
     *
     * ★ 2026-11-09：优先读 `roam.theme_garb`（我们自己那份），再退回 garb.conf。
     *   原因：宿主会用自己的数据覆盖 garb.conf（实测出现 name 为空），
     *   而真正喂给宿主的就是 theme_garb —— 它才是「当前生效」的准确来源。
     */
    fun currentName(ctx: Context): String {
        val own = Prefs.string(K_ROAM_THEME_GARB)
        if (own.isNotBlank()) {
            val obj = runCatching { JSONObject(own) }.getOrNull()
            val name = obj?.optString("name", "").orEmpty().trim()
            if (name.isNotEmpty()) return name
        }
        val conf = garbConf(ctx)
        if (!conf.isFile) return ""
        val obj = runCatching { JSONObject(conf.readText()) }.getOrNull() ?: return ""
        val name = obj.optString("name", "").trim()
        return name.ifEmpty { obj.optString("colorName", "").trim() }
    }

    /** 应用一份已规范化的 `{"user_equip":{…}}` 主题。 */
    fun apply(ctx: Context, normalizedJson: String, onDone: (String) -> Unit) {
        val eq = runCatching {
            val root = JSONObject(normalizedJson)
            root.optJSONObject("user_equip") ?: root
        }.getOrNull()
        if (eq == null) {
            onDone("主题 JSON 里没有 user_equip")
            return
        }
        Thread({
            val msg = runCatching { applyInner(ctx, eq) }
                .getOrElse { "应用失败：" + it.javaClass.simpleName + " " + (it.message ?: "") }
            onDone(msg)
        }, "theme-apply").apply { isDaemon = true }.start()
    }

    private fun applyInner(ctx: Context, eq: JSONObject): String {
        val skinId = eq.optLong("id", eq.optLong("item_id", -1L))
        if (skinId <= 0L) return "皮肤 id 为空"
        val props = eq.optJSONObject("properties") ?: eq.optJSONObject("data")
        val ver = props?.optLong("ver", eq.optLong("ver", 0L)) ?: eq.optLong("ver", 0L)
        val pkgUrl = props?.optString("package_url", "")?.trim()
            ?: eq.optString("package_url", "").trim()

        // ★ 2026-11-09：从「装扮库（离线）」入库的条目**没有 package_url**（skin.db 里就没有），
        //   但它们带全套资源图 URL。之前这里直接报「没有 package_url，无法下载资源包」，
        //   于是「我的主题」里点这一条会失败。现在退回按 properties 逐图下载的路径。
        if (pkgUrl.isEmpty()) {
            if (props == null) return "这份装扮既没有 package_url 也没有 properties"
            val dir = File(File(ctx.filesDir, "garb/" + AccountsCompat.mid(ctx)), "$skinId")
                .apply { mkdirs() }
            val n = downloadProps(props, dir)
            if (n <= 0) return "资源图一张都没下载成功，检查网络"
            val name = eq.optString("name", "").ifEmpty { "未命名" }
            val garb = buildGarbFromProps(skinId, name, props, dir)
            garbConf(ctx).writeText(garb.toString())
            Prefs.putLocal(K_ROAM_THEME_GARB, garb.toString())
            setCurrentEquip(eq)
            sendGarbBroadcast(ctx, garb.toString())
            Logger.i(TAG, "applyInner(props): id=$skinId res=$n nameLen=" + name.length)
            return "已应用「$name」，返回首页即可看到"
        }

        val mid = AccountsCompat.mid(ctx)
        val garbDir = File(ctx.filesDir, "garb/$mid")
        val assetsDir = File(garbDir, "$skinId/$ver").also { it.mkdirs() }
        val pkgFile = File(garbDir, "$skinId.zip")
        pkgFile.parentFile?.mkdirs()

        download(pkgUrl, pkgFile)
        unzip(pkgFile, assetsDir)
        pkgFile.delete()

        val garb = convertToGarb(eq, assetsDir, skinId, ver)
        garbConf(ctx).writeText(garb.toString())
        // ★ 2026-11-08：宿主会用自己的数据覆盖 garb.conf（真机日志里出现 nameLen=0 就是被覆盖后读到的）。
        //   所以再存一份「我们自己的」到配置里，钩子优先读它，不再受磁盘文件影响。
        Prefs.putLocal(K_ROAM_THEME_GARB, garb.toString())
        // ★ 2026-11-10：「皮肤生效、部分部件回原版」的根因之一 —— 这条 zip 路径只写了
        //   theme_garb（Garb 主结构），没写 theme_json（宿主分部件读的 user_equip）。
        //   于是重启后宿主重拉 /x/resource/show/skin，用旧 user_equip 把部件换回去。
        setCurrentEquip(eq)

        val action = ctx.packageName + ".garb.GARB_CHANGE"
        ctx.sendBroadcast(Intent(action).apply {
            putExtra("key_broadcast_data_type", 1)
            putExtra("key_garb_data", garb.toString())
            putExtra("key_theme_change_sync_garb", false)
            putExtra("key_theme_change_should_report", false)
            putExtra("key_theme_change_sync_from_main_process", false)
        })
        val name = eq.optString("name", "").ifEmpty { "未命名" }
        Logger.i(TAG, "applied id=$skinId mid=$mid nameLen=" + name.length)
        return "已应用「$name」，返回首页即可看到"
    }


    /** 入库（user_equip 形态）+ 设为当前主题（三条应用路径共用）。 */
    private fun saveToLibrary(itemId: Long, name: String, props: JSONObject) {
        runCatching {
            val eq = JSONObject()
                .put("item_id", itemId)
                .put("name", name)
                .put("properties", props)
            ThemeLibrary.save(JSONObject().put("user_equip", eq).toString(), name)
            setCurrentEquip(eq)
            Logger.i(TAG, "library saved nameLen=" + name.length)
        }.onFailure { Logger.w(TAG, "library save failed " + it.javaClass.simpleName) }
    }

    /**
     * **把「当前装扮」写进宿主分部件读的那份 theme_json**（2026-11-10 修「部件回原版」）。
     *
     * 宿主有两套数据源，缺一不可：
     * ```
     * 主题主结构（颜色/底栏/背景图） ← Garb 对象  ← 我们钩子喂 theme_garb
     * 分部件（头像框/表情/空间背景/加载动画…） ← /x/resource/show/skin 的 data.user_equip
     *                                            ← SkinJsonFeature 改写，读 theme_json
     * ```
     * 之前「我的主题」里切主题只写 theme_garb（zip 路径），theme_json 还停在上一次，
     * 于是重启后宿主重拉 skin 接口：皮肤主体生效、分部件被旧 equip 换回原版。
     *
     * 这里统一写入；若新 equip 自己没带 suit_items，先把旧的（含 theme_garb 里手动应用的部件）
     * 保留下来，避免「换主题顺手把已应用的部件清空」。
     */
    internal fun setCurrentEquip(eq: JSONObject) {
        runCatching {
            if (eq.optJSONObject("suit_items") == null) {
                val old = runCatching {
                    JSONObject(Prefs.string(Prefs.K_ROAM_THEME_JSON))
                }.getOrNull()?.optJSONObject("user_equip")?.optJSONObject("suit_items")
                if (old != null) eq.put("suit_items", JSONObject(old.toString()))
            }
            mergeSuitItemsFromGarb(eq)
            Prefs.putLocal(Prefs.K_ROAM_THEME_JSON, JSONObject().put("user_equip", eq).toString())
            Prefs.putLocal(Prefs.K_ROAM_SKIN, true)
        }.onFailure { Logger.w(TAG, "setCurrentEquip failed " + it.javaClass.simpleName) }
    }

    /**
     * 把 `theme_garb.suit_items` 里的部件合并进 [eq]（2026-11-10）。
     *
     * 「装扮详情」里逐个应用部件时只写 theme_garb；宿主读分部件读的是 user_equip.suit_items，
     * 两边不同步 = 应用成功但重启后回原版。合并时以 theme_garb 的为准（那是用户最后应用的）。
     */
    internal fun mergeSuitItemsFromGarb(eq: JSONObject) {
        val garb = runCatching {
            JSONObject(Prefs.string(K_ROAM_THEME_GARB))
        }.getOrNull()?.optJSONObject("suit_items") ?: return
        val suit = eq.optJSONObject("suit_items")
            ?: JSONObject().also { eq.put("suit_items", it) }
        for (cat in garb.keys()) {
            val v = garb.opt(cat) ?: continue
            // 深拷贝：JSONObject/JSONArray 是引用类型，直接 put 会让两份配置互相牵动。
            val copy = when (v) {
                is JSONObject -> JSONObject(v.toString())
                is JSONArray -> JSONArray(v.toString())
                else -> v
            }
            suit.put(cat, copy)
        }
    }

    /**
     * 应用一个**分部件**（2026-11-10）：theme_garb 与 theme_json 同时写。
     *
     * 只写 theme_garb 的话，宿主的头像框/表情/空间背景仍读服务端 user_equip → 看着像「没生效」。
     */
    internal fun writeSuitItem(cat: String, item: JSONObject) {
        runCatching {
            val raw = Prefs.string(Prefs.K_ROAM_THEME_JSON)
            val root = runCatching { JSONObject(raw.ifBlank { "{}" }) }
                .getOrDefault(JSONObject())
            val eq = root.optJSONObject("user_equip")
                ?: JSONObject().also { root.put("user_equip", it) }
            val suit = eq.optJSONObject("suit_items")
                ?: JSONObject().also { eq.put("suit_items", it) }
            suit.put(cat, JSONArray().put(JSONObject(item.toString())))
            Prefs.putLocal(Prefs.K_ROAM_THEME_JSON, root.toString())
            Prefs.putLocal(Prefs.K_ROAM_SKIN, true)
            Logger.i(TAG, "suit item synced to theme_json cat=" + cat)
        }.onFailure { Logger.w(TAG, "writeSuitItem failed " + it.javaClass.simpleName) }
    }

    /** 发换肤广播（三条路径共用）。 */
    private fun sendGarbBroadcast(ctx: Context, garbJson: String) {
        val action = ctx.packageName + ".garb.GARB_CHANGE"
        ctx.sendBroadcast(Intent(action).apply {
            putExtra("key_broadcast_data_type", 1)
            putExtra("key_garb_data", garbJson)
            putExtra("key_theme_change_sync_garb", false)
            putExtra("key_theme_change_should_report", false)
            putExtra("key_theme_change_sync_from_main_process", false)
        })
    }

    private fun garbConf(ctx: Context): File =
        File(File(ctx.filesDir, "garb/" + AccountsCompat.mid(ctx)), "garb.conf")

    private fun download(url: String, out: File, maxBytes: Long = MAX_DOWNLOAD_BYTES) {
        var c: HttpURLConnection? = null
        try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
            }
            if (c.responseCode !in 200..299) {
                throw IllegalStateException("皮肤包下载失败 HTTP ${c.responseCode}")
            }
            val declared = c.contentLengthLong
            if (declared > maxBytes) throw IOException("下载内容超过上限")
            var total = 0L
            c.inputStream.use { input ->
                out.outputStream().use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("下载内容超过上限")
                        fos.write(buf, 0, n)
                    }
                }
            }
            if (total <= 0L) throw IOException("下载内容为空")
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /**
     * 解压装扮包到 [dir]。
     *
     * ★ 2026-12-04 安全批1（Zip Slip + zip bomb）：装扮包来自服务端 `package_url`
     *   或用户导入的主题包，属**不可信输入**。原实现直接 `File(dir, e.name)`，
     *   一条 `../../databases/x.db` 的条目就能写到 filesDir 之外的任意位置。
     *   现在三道闸：
     *   1. 目标路径 canonical 化后必须仍在 [dir] 之内；
     *   2. 单条目写入上限 [MAX_UNZIP_ENTRY_BYTES]；
     *   3. 整包写入总量上限 [MAX_UNZIP_TOTAL_BYTES]。
     */
    private fun unzip(zip: File, dir: File) {
        val root = dir.canonicalFile
        val rootPrefix = root.path + File.separator
        var total = 0L
        ZipInputStream(zip.inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val target = runCatching { File(root, e.name).canonicalFile }.getOrNull()
                if (target == null ||
                    (target.path != root.path && !target.path.startsWith(rootPrefix))
                ) {
                    Logger.w(TAG, "unzip: skip out-of-root entry")
                    e = zis.nextEntry
                    continue
                }
                if (e.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    val written = runCatching {
                        copyCapped(zis, target, MAX_UNZIP_ENTRY_BYTES)
                    }.getOrElse {
                        Logger.w(TAG, "unzip: entry rejected " + it.javaClass.simpleName)
                        0L
                    }
                    total += written
                    if (total > MAX_UNZIP_TOTAL_BYTES) {
                        Logger.w(TAG, "unzip: total size exceeded, abort")
                        break
                    }
                }
                e = zis.nextEntry
            }
        }
    }

    /** 带上限的拷贝：超过 [limit] 抛异常（由调用方记日志并跳过该条目）。 */
    private fun copyCapped(input: java.io.InputStream, out: File, limit: Long): Long {
        var written = 0L
        try {
            out.outputStream().use { os ->
                val buf = ByteArray(8 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    written += n
                    if (written > limit) throw IllegalStateException("entry exceeds $limit bytes")
                    os.write(buf, 0, n)
                }
            }
        } catch (t: Throwable) {
            // 超限/中断的半截文件不留在磁盘上
            runCatching { out.delete() }
            throw t
        }
        return written
    }

    /**
     * 从离线索引直接应用装扮（2026-11-08）。
     *
     * 与 [apply] 的区别：这里**不下载 zip**。索引里的 properties 已经把资源都给了
     * 独立图片 URL（`i0.hdslb.com/bfs/garb/item/...`），宿主的图片加载器能直接吃
     * http URL，所以把 URL 原样填进 Garb 的 `*Path` 字段即可。
     *
     * @return 给人看的结果文案
     */
    fun applyFromProps(
        ctx: Context,
        itemId: Long,
        name: String,
        props: JSONObject,
        onResult: (String) -> Unit,
    ): String {
        // ★★ 2026-12-06：
        //   调用方从「装扮库 → 皮肤」应用时传的是**空名字**，于是 Garb.name 为空，
        //   主题库里那一行就退化成 `装扮#63784`。名字在入口处补全一次，
        //   后面 Garb / 主题库 / 当前皮肤标题都跟着对。
        val realName = resolveName(ctx, itemId, name)
        return runCatching {
            // ★ 2026-11-09 关键修正：skin.db 里 99.7% 的条目**带 package_url**（完整主题 zip），
            //   第一版索引漏掉了它，才被迫逐张下图。现在优先走 zip：解压后拿到 MP4/SVGA/动态图
            //   等全部资源，和官方主题包完全一致。
            val pkgUrl = props.optString("package_url", "").trim()
            if (pkgUrl.startsWith("http")) {
                val mid = AccountsCompat.mid(ctx)
                val garbDir = File(ctx.filesDir, "garb/$mid")
                val ver = props.optLong("ver", 0L)
                val assetsDir = File(garbDir, "$itemId/$ver").also { it.mkdirs() }
                val pkgFile = File(garbDir, "$itemId.zip")
                pkgFile.parentFile?.mkdirs()
                download(pkgUrl, pkgFile)
                unzip(pkgFile, assetsDir)
                pkgFile.delete()
                val garb = convertToGarb(
                    JSONObject().put("name", realName).put("properties", props),
                    assetsDir, itemId, ver,
                )
                garbConf(ctx).writeText(garb.toString())
                Prefs.putLocal(K_ROAM_THEME_GARB, garb.toString())
                saveToLibrary(itemId, realName, props)
                sendGarbBroadcast(ctx, garb.toString())
                Logger.i(TAG, "apply_from_props: zip ok id=$itemId nameLen=" + realName.length)
                val msg = "已应用「$realName」，返回首页即可看到"
                onResult(msg)
                return@runCatching msg
            }

            // 兜底：没有 package_url 的老数据 → 逐图下载
            val assetsDir = File(File(ctx.filesDir, "garb/" + AccountsCompat.mid(ctx)), itemId.toString())
                .apply { mkdirs() }
            val downloaded = downloadProps(props, assetsDir)
            Logger.i(TAG, "apply_from_props: downloaded " + downloaded + " resources")
            val garb = buildGarbFromProps(itemId, realName, props, assetsDir)
            garbConf(ctx).writeText(garb.toString())
            // 与 apply() 同样的双份存储：宿主会覆盖磁盘 garb.conf，钩子读这份
            Prefs.putLocal(K_ROAM_THEME_GARB, garb.toString())
            //   applyFromProps 之前只写了 garb.conf，没进主题库，所以「我的主题」里看不到。
            //   这里补一份 user_equip 形态的条目入库（与仓库/爬取路径同一种格式）。
            saveToLibrary(itemId, realName, props)
            // 与 apply() 同一个广播（复用公共函数）
            sendGarbBroadcast(ctx, garb.toString())
            Logger.i(TAG, "apply_from_props: ok id=$itemId nameLen=" + realName.length)
            val msg = "已应用「$realName」"
            onResult(msg)
            msg
        }.getOrElse {
            Logger.w(TAG, "apply_from_props failed " + it.javaClass.simpleName)
            val msg = "应用失败：" + it.javaClass.simpleName
            onResult(msg)
            msg
        }
    }

    /**
     * 补全装扮名（2026-12-06）。
     *
     * 「装扮库 → 皮肤 → 应用」这条链路上 `applyFromProps` 收到的是空名字，
     * 于是写进 Garb 的 `name` 为空、主题库里那条记录只剩 `装扮#<id>`。
     * 这里按 id 回查本地库 → 离线索引 → 在线目录，实在拿不到才用编号占位。
     */
    internal fun resolveName(ctx: Context, itemId: Long, given: String): String {
        val g = given.trim()
        if (g.isNotEmpty()) return g
        runCatching {
            SkinLibraryStore.all(ctx).firstOrNull { it.id == itemId }?.name
        }.getOrNull()?.trim()?.let { if (it.isNotEmpty()) return it }
        runCatching {
            SkinIndex.all(ctx).firstOrNull { it.id == itemId }?.name
        }.getOrNull()?.trim()?.let { if (it.isNotEmpty()) return it }
        runCatching {
            SkinMall.cached().firstOrNull { it.id == itemId }?.name
        }.getOrNull()?.trim()?.let { if (it.isNotEmpty()) return it }
        return "装扮#$itemId"
    }

    /** 把这套装扮的资源图下载到本地（文件名 = 资源键），返回成功数量。 */
    private fun downloadProps(props: JSONObject, dir: File): Int {
        var ok = 0
        for (key in SkinIndex.RES_KEYS) {
            val url = props.optString(key)
            if (!url.startsWith("http")) continue
            // 扩展名沿用 URL 的（.png/.jpg/.webp/.bin），Garb 只按文件名匹配
            val ext = url.substringAfterLast('.', "png").take(4).lowercase()
                .let { if (it.any { c -> !c.isLetterOrDigit() }) "png" else it }
            val out = File(dir, "$key.$ext")
            if (out.isFile && out.length() > 0) {
                ok++
                continue
            }
            val got = runCatching {
                download(url, out, MAX_PROP_BYTES)
                out.length() > 0
            }.getOrDefault(false)
            if (got) ok++ else Logger.w(TAG, "apply_from_props: download fail " + key)
        }
        return ok
    }

    /** properties → 宿主 Garb JSON（优先用已下载的本地资源，缺失则退回远程 URL）。 */
    private fun buildGarbFromProps(
        itemId: Long,
        name: String,
        data: JSONObject,
        assetsDir: File?,
    ): JSONObject {
        val garb = JSONObject()
        garb.put("id", itemId)
        garb.put("name", name)
        garb.put("ver", 0L)
        garb.put("loadAllFile", true)
        val light = data.optString("color_mode") == "light"
        garb.put("fontColor", hexToInt(data.optString("color")))
        garb.put("mainFontColor", hexToInt(data.optString("color")))
        garb.put("secondaryPageColor", hexToInt(data.optString("color_second_page")))
        garb.put("darkMode", light)
        garb.put("mainDarkMode", light)
        garb.put("sideBgColor", hexToInt(data.optString("side_bg_color")))
        garb.put("sideLineColor", hexToInt(data.optString("side_line_color")))
        garb.put("tailColor", hexToInt(data.optString("tail_color")))
        // 宿主 TabHost 的文字选中色读的是 getTailSelectedColor（Garb 字段 tailSelectedColor）；
        // 旧版只写了 tailColor，导致 rco2.b() 判定主题色不完整 → 文字回落到默认 Ga7（不可见）。
        garb.put("tailSelectedColor", hexToInt(data.optString("tail_color_selected")))
        garb.put("btnBgStartColor", hexToInt(data.optString("pub_btn_shade_color_top")))
        garb.put("btnBgEndColor", hexToInt(data.optString("pub_btn_shade_color_bottom")))
        garb.put("btnIconColor", hexToInt(data.optString("pub_btn_plus_color")))
        garb.put("animateLoop", data.optString("tail_icon_ani_mode") == "cycle")
        garb.put("mineAnimateLoop", data.optString("head_myself_mp4_play") == "loop")
        garb.put("tailColorModel", data.optString("tail_icon_mode") == "color")
        garb.put("tailIconColor", hexToInt(data.optString("tail_icon_color")))
        garb.put("tailIconColorNight", hexToInt(data.optString("tail_icon_color_dark")))
        garb.put("tailIconColorSelected", hexToInt(data.optString("tail_icon_color_selected")))
        garb.put("tailIconColorSelectedNight", hexToInt(data.optString("tail_icon_color_selected_dark")))

        // 2026-11-09：优先用已下载的本地文件（file://），没有才退回远程 URL。
        //   实测只塞 http URL 时宿主只认颜色、图全丢。
        // 2026-11-10：递归收集（逐图下载是扁平目录，但旧数据可能带子目录）
        val local = HashMap<String, File>()
        runCatching {
            assetsDir?.walkTopDown()?.filter { it.isFile }?.forEach {
                local.putIfAbsent(it.nameWithoutExtension, it)
            }
        }
        fun url(key: String): String {
            local[key]?.let { return "file://" + it.absolutePath }
            val v = data.optString(key)
            return if (v.startsWith("http")) v else ""
        }
        // ★ 2026-12-24：新版装扮（226510101 / 314236601 等）的资源包里只有 head_myself_bg.*，
        //   没有 head_myself_squared_bg.*；properties 里又只给了 squared 的远程 URL。
        //   宿主我的页背景读的是 headMineSquaredBgPath，远程 URL 在 garb 里加载不出来 →
        //   新主题「我的页没有主题背景」。这里本地 squared 缺失时用本地 head_myself_bg 顶上。
        fun localMine(key: String): String = local[key]?.let { "file://" + it.absolutePath }.orEmpty()
        fun remoteMine(key: String): String = data.optString(key).let { if (it.startsWith("http")) it else "" }
        val mineBgLocal = localMine("head_myself_bg")
        val mineSquaredLocal = localMine("head_myself_squared_bg")
        val mineBg = mineBgLocal.ifEmpty { mineSquaredLocal }
            .ifEmpty { remoteMine("head_myself_bg") }.ifEmpty { remoteMine("head_myself_squared_bg") }
        val mineSquared = mineSquaredLocal.ifEmpty { mineBgLocal }
            .ifEmpty { remoteMine("head_myself_squared_bg") }.ifEmpty { remoteMine("head_myself_bg") }
        garb.put("headBgPath", url("head_bg"))
        garb.put("headTabBgPath", url("head_tab_bg"))
        garb.put("sideBgPath", url("side_bg"))
        garb.put("sideBottomBgPath", url("side_bg_bottom"))
        garb.put("tailBgPath", url("tail_bg"))
        garb.put("headMineBgPath", mineBg)
        garb.put("headMineSquaredBgPath", mineSquared)
        garb.put("headMineBgAnimatorPath", url("head_myself_mp4_bg"))
        garb.put("btnIconPath", url("tail_icon_pub_btn_bg"))
        garb.put("btnIconSelectedPath", url("tail_icon_selected_pub_btn_bg"))
        val icons = arrayOf("main", "channel", "dynamic", "shop", "myself")
        garb.put("tailIconPath", JSONArray().apply {
            icons.forEach { put(url("tail_icon_$it")) }
        })
        garb.put("tailIconSelectedPath", JSONArray().apply {
            icons.forEach { put(url("tail_icon_selected_$it")) }
        })
        garb.put("force", false)
        garb.put("changeable", true)
        garb.put("primaryOnly", false)
        garb.put("op", false)
        return garb
    }

    private fun hexToInt(s: String?): Int {
        if (s.isNullOrBlank()) return 0
        return runCatching { android.graphics.Color.parseColor(s) }.getOrDefault(0)
    }

    /**  `convertToGarb` 同形：properties + 本地资源目录 → 宿主可读的 garb JSON。 */
    private fun convertToGarb(
        eq: JSONObject,
        assetsDir: File,
        skinId: Long,
        ver: Long,
    ): JSONObject {
        // ★ 2026-11-10：zip 里的资源经常在子目录（assets/…），只列顶层会**整排丢图**
        //   （底栏图标一个空 → 宿主回退整排原版），所以递归收集。
        val paths = HashMap<String, String>()
        runCatching {
            assetsDir.walkTopDown().filter { it.isFile }.forEach {
                paths.putIfAbsent(it.nameWithoutExtension, "file://" + it.absolutePath)
            }
        }
        val data = eq.optJSONObject("properties") ?: eq.optJSONObject("data")
        val garb = JSONObject()
        garb.put("id", skinId)
        garb.put("name", eq.optString("name", ""))
        garb.put("ver", ver)
        garb.put("loadAllFile", true)
        if (data != null) {
            val light = data.optString("color_mode") == "light"
            garb.put("fontColor", hexToInt(data.optString("color")))
            garb.put("mainFontColor", hexToInt(data.optString("color")))
            garb.put("secondaryPageColor", hexToInt(data.optString("color_second_page")))
            garb.put("darkMode", light)
            garb.put("mainDarkMode", light)
            garb.put("sideBgColor", hexToInt(data.optString("side_bg_color")))
            garb.put("sideLineColor", hexToInt(data.optString("side_line_color")))
            garb.put("tailColor", hexToInt(data.optString("tail_color")))
            // 宿主 TabHost 的文字选中色读的是 getTailSelectedColor（Garb 字段 tailSelectedColor）；
            // 旧版只写了 tailColor，导致 rco2.b() 判定主题色不完整 → 文字回落到默认 Ga7（不可见）。
            garb.put("tailSelectedColor", hexToInt(data.optString("tail_color_selected")))
            garb.put("btnBgStartColor", hexToInt(data.optString("pub_btn_shade_color_top")))
            garb.put("btnBgEndColor", hexToInt(data.optString("pub_btn_shade_color_bottom")))
            garb.put("btnIconColor", hexToInt(data.optString("pub_btn_plus_color")))
            garb.put("hasAnimate", data.optBoolean("tail_icon_ani"))
            garb.put("animateLoop", data.optString("tail_icon_ani_mode") == "cycle")
            garb.put("mineAnimateLoop", data.optString("head_myself_mp4_play") == "loop")
            garb.put("tailColorModel", data.optString("tail_icon_mode") == "color")
            garb.put("tailIconColor", hexToInt(data.optString("tail_icon_color")))
            garb.put("tailIconColorNight", hexToInt(data.optString("tail_icon_color_dark")))
            garb.put("tailIconColorSelected", hexToInt(data.optString("tail_icon_color_selected")))
            garb.put("tailIconColorSelectedNight", hexToInt(data.optString("tail_icon_color_selected_dark")))
        }
        // 缺图时退回 properties 里的远程 URL（宿主的图片加载器能吃 http），
        // 空字符串会让宿主认为「这个主题没有这张图」→ 该部件回原版。
        fun url(key: String): String {
            paths[key]?.let { return it }
            val v = data?.optString(key).orEmpty()
            return if (v.startsWith("http")) v else ""
        }
        // ★ 2026-12-24：同 buildGarbFromProps —— 新版装扮 zip 里只有 head_myself_bg.*，
        //   properties 里却只有 head_myself_squared_bg 的远程 URL；宿主我的页背景读
        //   headMineSquaredBgPath，远程 URL 加载不出来。本地 squared 缺失时用本地 head_myself_bg 顶上。
        fun remoteMine(key: String): String = data?.optString(key).orEmpty().let { if (it.startsWith("http")) it else "" }
        val mineBgLocal = paths["head_myself_bg"].orEmpty()
        val mineSquaredLocal = paths["head_myself_squared_bg"].orEmpty()
        val mineBg = mineBgLocal.ifEmpty { mineSquaredLocal }
            .ifEmpty { remoteMine("head_myself_bg") }.ifEmpty { remoteMine("head_myself_squared_bg") }
        val mineSquared = mineSquaredLocal.ifEmpty { mineBgLocal }
            .ifEmpty { remoteMine("head_myself_squared_bg") }.ifEmpty { remoteMine("head_myself_bg") }
        garb.put("headBgPath", url("head_bg"))
        garb.put("headTabBgPath", url("head_tab_bg"))
        garb.put("sideBgPath", url("side_bg"))
        garb.put("sideBottomBgPath", url("side_bg_bottom"))
        garb.put("tailBgPath", url("tail_bg"))
        garb.put("headMineBgPath", mineBg)
        garb.put("headMineSquaredBgPath", mineSquared)
        garb.put("headMineBgAnimatorPath", url("head_myself_mp4_bg"))
        garb.put("btnIconPath", url("tail_icon_pub_btn_bg"))
        garb.put("btnIconSelectedPath", url("tail_icon_selected_pub_btn_bg"))
        val icons = arrayOf("main", "channel", "dynamic", "shop", "myself")
        garb.put("tailIconPath", JSONArray().apply {
            icons.forEach { put(url("tail_icon_$it")) }
        })
        garb.put("tailIconSelectedPath", JSONArray().apply {
            icons.forEach { put(url("tail_icon_selected_$it")) }
        })
        garb.put("force", false)
        garb.put("changeable", true)
        garb.put("primaryOnly", false)
        garb.put("op", false)
        return garb
    }

    // ---- 本地 zip 导入（2026-12-25）----------------------------------------

    /** zip 内可选的元信息文件名（发送方塞进去的 id / name / properties）。 */
    const val META_ENTRY = "_bilipnp.json"

    /**
     * **纯本地导入装扮**：不联网，直接从用户选的 zip 解压生效。
     *
     * 与 [apply] 的区别：
     * - [apply] 走 `package_url` 下载（依赖 B 站 CDN 存活）；
     * - 本方法只用调用方移交的私有临时 zip 文件，`package_url` 完全用不上。
     *
     * zip 里除主题资源外，**推荐**带一份 [META_ENTRY]：
     * ```json
     * { "id": 1140, "name": "阴阳师·平安物语", "properties": { …原 properties … } }
     * ```
     * 没有它时退回「从文件名里抠数字当 id」，但缺 properties 会导致颜色/部件缺失，
     * 只作为兜底。元信息解压上限 [ThemeZipLimits.MAX_META_BYTES]，避免小压缩包膨胀成 OOM。
     *
     * 落地位置与联网路径一致：`files/garb/<mid>/<id>/<ver>/`，
     * 之后写 `garb.conf` + `theme_json` + 广播，宿主立即生效。
     */
    internal fun applyFromLocalZip(ctx: Context, zip: File, fileName: String?, onDone: (String) -> Unit) {
        Thread({
            val msg = runCatching { applyFromLocalZipInner(ctx, zip, fileName) }
                .getOrElse { "导入失败：" + it.javaClass.simpleName }
            // 临时文件由本方法拥有；成功、拒绝或异常都必须清理。
            runCatching { zip.delete() }
            Handler(Looper.getMainLooper()).post { onDone(msg) }
        }, "local-skin-import").apply { isDaemon = true }.start()
    }

    private fun applyFromLocalZipInner(ctx: Context, zip: File, fileName: String?): String {
        if (!zip.isFile || zip.length() < 64) return "文件是空的，不是有效的装扮包"

        // ① 先读元信息（有的包带、有的不带）。绝不对不可信 entry 调用 readBytes()。
        var meta: JSONObject? = null
        var metaTooLarge = false
        runCatching {
            ZipInputStream(zip.inputStream()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val n = e.name.substringAfterLast('/')
                    if (n == META_ENTRY) {
                        val raw = runCatching {
                            ThemeZipLimits.readEntryCapped(zis, ThemeZipLimits.MAX_META_BYTES)
                        }.getOrElse { t ->
                            if (t is ThemeZipLimits.EntryTooLargeException) metaTooLarge = true
                            null
                        }
                        if (raw != null) {
                            meta = runCatching { JSONObject(raw.toString(Charsets.UTF_8)) }.getOrNull()
                        }
                        break
                    }
                }
            }
        }
        if (metaTooLarge) {
            return "认不出这份包：$META_ENTRY 超过 ${ThemeZipLimits.MAX_META_BYTES / 1024} KiB"
        }

        val idFromMeta = meta?.optLong("id", -1L) ?: -1L
        val idFromName = Regex("(\\d{3,})").find(fileName.orEmpty())
            ?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        val skinId = if (idFromMeta > 0) idFromMeta else idFromName
        if (skinId <= 0) {
            return "认不出这份包：zip 里缺少 $META_ENTRY，文件名里也没有编号"
        }

        val props = meta?.optJSONObject("properties")
        val name = meta?.optString("name", "").orEmpty().ifEmpty { "本地装扮 $skinId" }
        val ver = props?.optLong("ver", 0L) ?: 0L

        // ② 解压到宿主认的目录
        val mid = AccountsCompat.mid(ctx)
        val assetsDir = File(File(ctx.filesDir, "garb/$mid"), "$skinId/$ver").apply { mkdirs() }
        unzip(zip, assetsDir)
        runCatching { File(assetsDir, META_ENTRY).delete() }

        // ③ 拼 user_equip → 走与联网路径相同的落地动作
        val eq = JSONObject().apply {
            put("id", skinId)
            put("name", name)
            if (ver > 0) put("ver", ver)
            if (props != null) put("properties", JSONObject(props.toString()))
        }
        val garb = convertToGarb(eq, assetsDir, skinId, ver)
        garbConf(ctx).writeText(garb.toString())
        Prefs.putLocal(K_ROAM_THEME_GARB, garb.toString())
        setCurrentEquip(eq)
        sendGarbBroadcast(ctx, garb.toString())
        Logger.i(TAG, "local zip import ok id=$skinId nameLen=" + name.length + " ver=$ver")
        return "已离线导入并应用「$name」，返回首页即可看到"
    }
}

/** 读宿主当前登录 mid —— 决定 `files/garb/<mid>/` 目录。 */
private object AccountsCompat {

    /**
     * 2026-11-08 关键修复：之前读 `files/account.json`（不存在）→ mid 恒为 0
     * → 写到 `garb/0/garb.conf`，而宿主读的是 `garb/<真实mid>/garb.conf`，
     * 所以「应用了没生效」。
     *
     * 现在的顺序：① 已有 garb.conf 的目录名；② 任一数字目录；③ 宿主 shared prefs。
     */
    fun mid(ctx: Context): Long {
        val garbRoot = File(ctx.filesDir, "garb")
        val dirs = runCatching { garbRoot.listFiles() }.getOrNull().orEmpty()
        dirs.firstOrNull { it.isDirectory && File(it, "garb.conf").isFile }
            ?.name?.toLongOrNull()?.let { if (it > 0) return it }
        dirs.mapNotNull { it.name.toLongOrNull() }.firstOrNull { it > 0 }?.let { return it }
        for (name in listOf("bili_account", "account", "bili_user")) {
            val sp = runCatching { ctx.getSharedPreferences(name, Context.MODE_PRIVATE) }
                .getOrNull() ?: continue
            for (k in listOf("mid", "user_mid", "account_mid", "current_mid")) {
                val v = runCatching { sp.getLong(k, 0L) }.getOrDefault(0L)
                if (v > 0) return v
                val s = runCatching { sp.getString(k, null) }.getOrNull()?.toLongOrNull() ?: 0L
                if (s > 0) return s
            }
        }
        return 0L
    }
}
