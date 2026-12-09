package com.bilipnp.app.feature.roam

import android.app.Activity
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **把本地表情插入评论区输入框**（2026-12-09）。
 *
 * ## 数据链路（9.21 反编译实证）
 *
 * ```
 * com.bilibili.app.comm.comment2.phoenix.view.CommentImageSetLayout
 *   public final void t0(ps22 ps22Var) {
 *       l lVar = ps22Var.d;          // comments/viewmodel/l
 *       l.k kVar = lVar.e;           // 输入框模型
 *       List<Picture> list = kVar.n; // ← 已选图片列表
 *       ... 每张 Picture 渲染缩略图
 *   }
 * ```
 *
 * `l.k.n` 是**普通 `List<Picture>`**（不是 Observable），发布时由
 * `CommentPublisher` 从这里读出来一起提交。
 *
 * ## 做法
 *
 * 1. hook `CommentImageSetLayout#t0`，第一次渲染时缓存 `l.k` 引用；
 * 2. 面板点表情 → 构造 `Picture`（`img_src` 用表情原图 URL）→ `kVar.n.add(...)`；
 * 3. 把 `kVar.f16288h`（`ObservableInt`，图片数量）设为新 size，
 *    触发 databinding 重新渲染缩略图。
 *
 * 只做「插进输入框」这一步，发送仍由用户点「发布」——和宿主自己的发图流程一致。
 */
internal object EmoteCommentHelper {

    private const val TAG = "roam"
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 144

    private const val IMAGE_SET_LAYOUT =
        "com.bilibili.app.comm.comment2.phoenix.view.CommentImageSetLayout"

    private const val PICTURE_CLS =
        "com.bilibili.app.comm.comment2.model.Picture"

    /** 缓存输入框模型 `l.k`（由 `CommentImageSetLayout#t0` 填充）。 */
    @Volatile
    private var commentKVar: Any? = null

    fun install(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(IMAGE_SET_LAYOUT, false, cl)
        val m = cls.declaredMethods.firstOrNull { it.name == "t0" && it.parameterCount == 1 }
            ?: return false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "comment.imageSet"))
            .intercept { chain ->
                runCatching {
                    val ps22 = chain.getArg(0) ?: return@runCatching
                    val l = ps22.javaClass.getField("d").get(ps22) ?: return@runCatching
                    val k = l.javaClass.getField("e").get(l) ?: return@runCatching
                    if (commentKVar !== k) {
                        commentKVar = k
                        Logger.i(TAG, "emote_comment: kVar captured")
                    }
                }
                chain.proceed()
            }
        HookRegistry.register(
            F, SITE, SIG + "#imageSet", true, true,
            "armed on CommentImageSetLayout#t0",
        )
        Logger.i(TAG, "emote_comment: hooked CommentImageSetLayout#t0")
        true
    }.getOrElse {
        Logger.w(TAG, "emote_comment: hook failed ${it.javaClass.simpleName}")
        false
    }

    private const val SIG = "comment.attach"

    /** 输入框是否可用（评论区打开过、拿到了模型）。 */
    fun available(): Boolean = commentKVar != null

    /**
     * 把 [item] 插进评论输入框的图片列表。
     *
     * @return true = 已插入（用户接着点「发布」即可一起发出去）
     */
    fun insert(act: Activity?, item: LocalEmotes.Item): Boolean {
        val k = commentKVar ?: run {
            Logger.i(TAG, "emote_comment: no kVar (评论区没打开过)")
            return false
        }
        return runCatching {
            val cl = k.javaClass.classLoader
            val field = k.javaClass.getField("n")
            @Suppress("UNCHECKED_CAST")
            var list = field.get(k) as? MutableList<Any?>
            if (list == null) {
                list = ArrayList<Any?>()
                field.set(k, list)
            }
            val pic = buildPicture(cl, item) ?: return false
            list.add(pic)
            // 图片数量是 ObservableInt，改它能触发 databinding 重新渲染缩略图
            runCatching {
                val cnt = k.javaClass.getField("f16288h").get(k)
                cnt?.javaClass?.getMethod("set", Int::class.javaPrimitiveType)
                    ?.invoke(cnt, list.size)
            }
            Logger.i(TAG, "emote_comment: inserted -> n=" + list.size)
            true
        }.getOrElse {
            Logger.w(TAG, "emote_comment: insert failed ${it.javaClass.simpleName}")
            false
        }
    }

    /** 反射构造 `Picture(src, width, height, size, icon, autoPlay, badge)`。 */
    private fun buildPicture(cl: ClassLoader?, item: LocalEmotes.Item): Any? {
        val cls = Class.forName(PICTURE_CLS, false, cl) ?: return null
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterCount == 7 }
            ?: return null
        ctor.isAccessible = true
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // 本地文件优先（表情可能已落盘）；否则只填 URL，宽高让宿主自己解
        val local = LocalEmotes.all().firstOrNull { it.url == item.url }
        val w: Double = if (opts.outWidth > 0) opts.outWidth.toDouble() else 200.0
        val h: Double = if (opts.outHeight > 0) opts.outHeight.toDouble() else 200.0
        return runCatching {
            ctor.newInstance(item.url, w, h, 0.0, null, false, null)
        }.getOrElse {
            Logger.w(TAG, "emote_comment: buildPicture failed ${it.javaClass.simpleName}")
            null
        }
    }
}