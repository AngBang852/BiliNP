package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **评论头像挂件本地替换**（从已删除的 `CommentBgLocalHook` 中拆出，2026-12-11）。
 *
 * 评论背景 / 点赞效果 / 加载动画 / 进度条四项下线后，评论区只剩「头像挂件」还需要
 * 跟账号装扮联动。9.21 评论区是 Compose 渲染，`BiliComment#getFace()` 是每条评论
 * 必调的唯一切口；在这里按 mid 判自己，把 `UserSailing.pendant`（`UserPendant`，
 * 字段 `f16333image`）写成 `PendantFeature` 记录的本地/官方 URL。
 */
internal object CommentPendantLocalHook {

    private const val TAG = "roam"
    private const val F = "roam.comment_pendant_local"
    private const val SITE = 154
    private const val SIG = "roam.comment_pendant(BiliComment#getFace)"

    private const val BILI_COMMENT = "com.bilibili.app.comm.comment2.model.BiliComment"
    private const val USER_PENDANT = "com.bilibili.app.comm.comment2.model.UserPendant"

    @Volatile
    private var getHits = 0

    fun install(xp: XposedInterface, cl: ClassLoader) {
        SelfMid.install(cl)
        val cls = runCatching { Class.forName(BILI_COMMENT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $BILI_COMMENT")
            return
        }
        val m = runCatching { cls.getMethod("getFace") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "method not found: getFace")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val ret = chain.proceed()
                    val comment = chain.thisObject ?: return@intercept ret
                    if (!PendantFeature.enabled()) return@intercept ret
                    val self = SelfMid.get()
                    if (self.isBlank()) return@intercept ret
                    val mid = runCatching {
                        val member = comment.javaClass.getField("mMember")
                            .also { it.isAccessible = true }.get(comment)
                        member?.javaClass?.getField("mMid")
                            ?.also { it.isAccessible = true }?.get(member)?.toString()
                    }.getOrNull()
                    if (mid != self) return@intercept ret
                    val url = GarbImageKeys.normalize(Prefs.string(PendantFeature.K_PENDANT_URL))
                    if (url.startsWith("http")) {
                        runCatching { ensureSelfPendant(comment, cl, url) }
                            .onFailure {
                                Logger.w(TAG, "comment_pendant set fail " + it.javaClass.simpleName)
                            }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            if (ok) "armed on BiliComment#getFace" else "hook() failed",
        )
        Logger.i(TAG, "comment_pendant: armed=" + ok)
    }

    /** 确保这条评论的模型里有 `UserPendant`，且挂件 URL 是本地那张。 */
    private fun ensureSelfPendant(comment: Any, cl: ClassLoader, url: String) {
        val member = runCatching {
            comment.javaClass.getField("mMember").also { it.isAccessible = true }.get(comment)
        }.getOrNull() ?: return
        val sailingField = runCatching {
            member.javaClass.getField("userSailing").also { it.isAccessible = true }
        }.getOrNull() ?: return
        var sailing = runCatching { sailingField.get(member) }.getOrNull()
        if (sailing == null) {
            val sailingCls = runCatching {
                Class.forName("$BILI_COMMENT\$UserSailing", false, cl)
            }.getOrNull() ?: return
            sailing = runCatching { sailingCls.getDeclaredConstructor().newInstance() }.getOrNull()
                ?: return
            runCatching { sailingField.set(member, sailing) }
        }
        val pendantField = runCatching {
            sailing.javaClass.getField("pendant").also { it.isAccessible = true }
        }.getOrNull() ?: return
        var pendant = runCatching { pendantField.get(sailing) }.getOrNull()
        if (pendant == null) {
            val pendantCls = runCatching { Class.forName(USER_PENDANT, false, cl) }.getOrNull()
                ?: return
            pendant = runCatching { pendantCls.getDeclaredConstructor().newInstance() }.getOrNull()
                ?: return
            runCatching { pendantField.set(sailing, pendant) }
        }
        val imgField = runCatching {
            pendant.javaClass.getField("f16333image").also { it.isAccessible = true }
        }.getOrNull() ?: return
        val old = runCatching { imgField.get(pendant) as? String }.getOrNull()
        if (old == url) return
        if (runCatching { imgField.set(pendant, url) }.isSuccess && getHits++ < 5) {
            Logger.i(TAG, "comment_pendant: set ok old.len=" + (old?.length ?: -1))
        }
    }
}
