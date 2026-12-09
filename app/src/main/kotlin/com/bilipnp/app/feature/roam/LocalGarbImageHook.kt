package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.io.File

/**
 * **五类部件的本地替换**（2026-11-14）：
 * 评论背景 / 动态卡片 / 点赞效果 / 加载动画 / 进度条。
 *
 * ## 机制（和空间头图同一套思路，但换成"精确 URL 命中"）
 *
 * 宿主渲染这些部件时，图地址来自它自己那份 `user_equip.suit_items`（我们已经通过
 * `ThemeApplyFeature.writeSuitItem` 写进去了，所以宿主**确实会去加载那个官方 URL**）。
 *
 * 这里 hook `com.bilibili.lib.image2.ImageRequestBuilder#url(String)`：
 *
 * - 只在该 URL **完全等于**我们记录下来的官方地址时替换
 *   （`roam.local.<cat>.src`，应用部件时写入）；
 * - 换成本地文件（`roam.local.<cat>.file`）的 `file://` Uri；
 * - 其它任何 URL 一概不碰 —— 不会出现「头像被换掉」那类误伤。
 *
 * 只影响本机渲染，服务端一个字节不动。
 */
internal object LocalGarbImageHook {

    private const val TAG = "roam"
    private const val F = "roam.local_garb_img"
    private const val SITE = 153
    private const val SIG = "roam.local_garb(ImageRequestBuilder#url exact match)"

    private const val BUILDER = "com.bilibili.lib.image2.ImageRequestBuilder"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(BUILDER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $BUILDER")
            return
        }
        val m = runCatching {
            cls.methods.firstOrNull {
                it.name == "url" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
            }
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "method not found: url(String)")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val raw = chain.getArg(0) as? String
                    val ret = chain.proceed()
                    if (raw != null) {
                        // ★ 2026-11-14 15:41 诊断：把"装扮类"图片的 URL 打出来
                        //   （变形后打，避免整条日志被脱敏机制吃掉），
                        //   用来反查评论区那个卡片到底加载的是哪个地址。
                        if (raw.contains("garb") && com.bilipnp.app.BuildConfig.DEBUG) {
                            // ★★ 2026-12-04 修（审核 P1-31）：这段是 2026-11-14 的一次性取证
                            //   （把装扮类图片 URL 落盘，反查评论区卡片加载的是哪个地址）。
                            //   它原来**在发布包里也跑** —— 每个进程最多 200 次外部存储 append，
                            //   既是隐私面（把用户资源地址写到 /sdcard）也是无谓 IO。
                            //   现在只在 debug 构建里执行。
                            runCatching {
                                if (urlLogN++ < 200) {
                                    val ctx = com.bilipnp.app.core.config.Prefs.appContext
                                    val d = ctx?.getExternalFilesDir("probe")
                                    if (d != null) File(d, "urls.txt").appendText(raw + "\n")
                                }
                            }
                        }
                        if (raw.contains("garb") && System.currentTimeMillis() - diagLast > 2000) {
                            diagLast = System.currentTimeMillis()
                            Logger.i(
                                TAG,
                                "img garb url: " + raw.replace("://", "~~").replace('.', '_')
                                    .replace('/', '~').take(90),
                            )
                        }
                        // 「点赞效果」等装扮素材宿主会先下载到
                        // `files/garb/<mid>/load_equip/<base64(原URL)>`，再把这个**文件路径**
                        // 交给 ImageRequestBuilder。不解码就会永远匹配不到 .src/.extra。
                        val effective = decodeEquipCachedUrl(raw) ?: raw
                        // ★ 2026-11-24 调用栈实测：加载动画是 `load_equip` 里的动图 webp，
                        //   由 `tv.danmaku.bili.widget.swiperefresh.SwipeRefreshLayout`
                        //   的 `setCustomImageStyle` 加载（栈里能看到 swiperefresh）。
                        //   ⇒ 命中这条栈且 loading 开关开，就换成本地加载动画。
                        // ★ 2026-11-24 03:05 回退：`SwipeRefreshLayout` 按**固定帧宽**切
                        //   `load_equip` 里的雪碧图，我们换成本地动图/单帧都会切错位，
                        //   实测显示成「裁剪不全的静图」。在没拿到帧参数之前先不做替换，
                        //   保持官方加载动画。
                        if (false && raw.contains("/load_equip/") &&
                            LocalGarbAssets.isOn("loading") &&
                            stackHas("swiperefresh")
                        ) {
                            val lf = LocalGarbAssets.animatedFile("loading")
                                ?: LocalGarbAssets.localFile("loading")
                            if (lf != null) {
                                runCatching {
                                    val uri = android.net.Uri.fromFile(File(lf.absolutePath))
                                    CompatReflect.callMethod(ret, "uri", uri)
                                }
                                if (loadHits++ < 4) Logger.i(TAG, "img load_equip -> loading local")
                                return@intercept ret
                            }
                        }
                        // 诊断：load_equip 的每个文件被谁加载（调用栈），用来建立「文件 ↔ 分类」映射
                        if (raw.contains("/load_equip/") && stackN++ < 30) {
                            runCatching {
                                val ctx = com.bilipnp.app.core.config.Prefs.appContext
                                val d = ctx?.getExternalFilesDir("probe")
                                if (d != null) {
                                    val sb = StringBuilder()
                                    sb.append("== ").append(effective.substringAfterLast('/')).append('\n')
                                    for (e in Thread.currentThread().stackTrace.drop(2).take(14)) {
                                        val cn = e.className
                                        if (cn.startsWith("java.") || cn.startsWith("android.os.") ||
                                            cn.startsWith("com.opensource")
                                        ) continue
                                        sb.append("   ").append(cn).append('.').append(e.methodName).append('\n')
                                    }
                                    File(d, "stack.txt").appendText(sb.toString())
                                }
                            }
                        }
                        val cat = matchCat(effective)
                        // ★★★ 2026-12-08 诊断：评论卡片图（1080×146）到底是**谁**在加载。
                        //   9.21 里 `BiliComment#getUserCardBg` / `MemberV2#getGarb`
                        //   / `viewmodel/l#e` 全部零命中，必须靠调用栈定位真实数据源。
                        if (effective.contains("1080w_146h") && cardStackN++ < 6) {
                            runCatching {
                                val d = com.bilipnp.app.core.config.Prefs.appContext
                                    ?.getExternalFilesDir("probe")
                                if (d != null) {
                                    val sb = StringBuilder()
                                    sb.append("== ").append(effective.substringAfterLast('/')).append('\n')
                                    for (e in Thread.currentThread().stackTrace.drop(2).take(18)) {
                                        val cn = e.className
                                        if (cn.startsWith("java.") || cn.startsWith("android.os.") ||
                                            cn.startsWith("com.opensource") || cn.startsWith("kotlin.")
                                        ) continue
                                        sb.append("   ").append(cn).append('.').append(e.methodName).append('\n')
                                    }
                                    File(d, "cardstack.txt").appendText(sb.toString())
                                }
                            }
                        }
                        // ★★ 2026-11-14 15:45：**评论卡片图（评论区右侧那个小卡片）**。
                        //   真机日志证明它加载的是 `https://i0.hdslb.com/bfs/garb/item/xxx.png`
                        //   —— 走的是图片层，而模型层（UserCardBg / protobuf getter）
                        //   怎么改都不影响它。这里直接在图片层按路径特征替换。
                        val cardImg = "roam.local.comment_bg.imgall"
                        if (cat == null &&
                            // ★★★ 22:12 **「应用动态卡片却进了评论背景」的真正原因就在这一行**：
                            //   评论区那张卡片一直读的是 **`card`（动态卡片）** 分类，
                            //   而 `card` 同时又负责动态卡片页 ⇒ 应用动态卡片就改了评论区。
                            //   现在评论区只认 `comment_bg` 自己的开关和文件。
                            LocalGarbAssets.isOn("comment_bg") &&
                            // ★ 2026-12-08 用户：「也把别人的背景也替换了」——
                            //   同一套装扮的卡面 URL 是共享的，按 URL 匹配会连别人的一起换。
                            //   现在必须同时处于「正在合成我这条评论」的身份窗口内。
                            CommentBgLocalHook.selfWindowOpen() &&
                            CommentBgLocalHook.isSelfCardUrl(effective)
                        ) {
                            val f = LocalGarbAssets.localFile("comment_bg")
                                ?: LocalGarbAssets.localFile("card_bg")
                            if (f != null) {
                                if (cardHits++ < 4) {
                                    Logger.i(TAG, "img garb card -> local")
                                }
                                runCatching {
                                    val uri = android.net.Uri.fromFile(File(f.absolutePath))
                                    CompatReflect.callMethod(ret, "uri", uri)
                                }
                            }
                        }
                        if (cat != null) {
                            val f = LocalGarbAssets.localFileForUrl(cat, effective)
                            if (f != null) {
                                runCatching {
                                    val uri = android.net.Uri.fromFile(File(f.absolutePath))
                                    CompatReflect.callMethod(ret, "uri", uri)
                                }.onSuccess { swapped++ }
                            }
                        }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            if (ok) "armed on $BUILDER#url (exact garb url match)" else "hook() failed",
        )
        Logger.i(TAG, "local_garb_img: armed=" + ok)
    }

    /** 命中计数（诊断用）。 */
    @Volatile
    private var swapped = 0
    @Volatile private var probeCount = 0

    @Volatile
    private var diagLast = 0L

    @Volatile
    private var stackN = 0

    /** 卡片图（1080×146）调用栈采样计数（2026-12-08 诊断）。 */
    private var cardStackN = 0

    @Volatile
    private var urlLogN = 0

    @Volatile
    private var loadHits = 0

    /** 当前调用栈里有没有某个包名片段。 */
    private fun stackHas(needle: String): Boolean =
        Thread.currentThread().stackTrace.any { it.className.contains(needle, true) }

    @Volatile
    private var cardHits = 0

    /**
     * 宿主缓存路径 → 原始官方 URL：
     * `…/files/garb/<mid>/load_equip/<base64(原URL)>`。
     *
     * 点赞动效（image_ani/.bin）走的就是这条路，不解码就永远匹配不到本地文件。
     */
    private fun decodeEquipCachedUrl(raw: String): String? {
        val marker = "/load_equip/"
        val i = raw.indexOf(marker)
        if (i < 0) return null
        var seg = raw.substring(i + marker.length).substringBefore('?')
        if (seg.isBlank()) return null
        seg = android.net.Uri.decode(seg)
        val tryDecode = { flags: Int ->
            String(android.util.Base64.decode(seg, flags), Charsets.UTF_8)
        }
        return runCatching {
            tryDecode(android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or
                android.util.Base64.NO_PADDING)
        }.recoverCatching {
            tryDecode(android.util.Base64.DEFAULT)
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    /** 这个 URL 是不是某个已启用分类的官方地址。 */
    private fun matchCat(url: String): String? {
        for (cat in LocalGarbAssets.CATS) {
            if (!LocalGarbAssets.isOn(cat)) continue
            // ★ 2026-11-22：统一交给 LocalGarbAssets.matchesSrc —— 它会同时比对
            //   `.src`（原图）与 `.alt`（预览方图），并做 query/@ 后缀归一化。
            //   原来只读 `.src` 精确比，一旦 apply 存的是 preview 方图就永远不命中。
            if (LocalGarbAssets.matchesSrc(cat, url)) return cat
        }
        return null
    }
}

/** 诊断文件目录（复用外部私有目录，adb 可 pull）。 */
private object LocalGarbAssetsProbe {
    fun dir(): java.io.File? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? android.content.Context
    }.getOrNull()?.getExternalFilesDir("probe")
}
