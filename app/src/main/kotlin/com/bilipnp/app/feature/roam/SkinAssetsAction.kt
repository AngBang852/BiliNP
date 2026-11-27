package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「配套资源存相册」入口（2026-11-09）。
 *
 * 用户问：「配套的收藏集、头像框、表情贴纸等等能配套下载么，还能使用？」
 *
 * 拆成两件事：
 * - **下载**：详情接口的 `suit_items` 里就是全套图片 URL（卡面/卡背/空间背景/
 *   头像框/表情图/点赞动效），`SkinAssets.saveToGallery` 负责拉下来写进系统相册。
 * - **使用**：头像框佩戴、表情发送、空间背景更换分别走宿主另外三条接口，
 *   不在 Garb 链路上（详见 `SkinAssets.kt` 文件尾注释），需要单独做。
 *
 * 这个动作只做「下载 + 存相册」，不碰应用状态，失败也不影响任何东西。
 */
internal object SkinAssetsAction {

    private const val TAG = "roam"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult("当前界面不可用，请重进设置页再试")
                return@post
            }
            val input = EditText(host).apply {
                hint = "装扮 item_id（例如 40834），可多个用逗号分隔"
                inputType = InputType.TYPE_CLASS_NUMBER
                setSingleLine(true)
            }
            AlertDialog.Builder(host, dialogThemeOf(host))
                .setTitle("配套资源存相册")
                .setMessage("会把这套装扮的卡面、卡背、空间背景、头像框、表情图等图片全部下载并保存到相册（Pictures/BiliNP）。")
                .setView(input)
                .setPositiveButton("开始") { _, _ ->
                    val ids = GarbCrawler.extractIds(input.text.toString())
                    if (ids.isEmpty()) {
                        onResult("没识别到 item_id")
                        return@setPositiveButton
                    }
                    onResult("正在下载 " + ids.size + " 套餐扮的配套资源…")
                    Thread {
                        var totalSaved = 0
                        var detailCount = 0
                        for (id in ids.take(10)) {
                            val detail = GarbCrawler.fetchDetail(id) ?: continue
                            detailCount++
                            totalSaved += SkinAssets.saveToGallery(host, id, detail)
                        }
                        Logger.i(TAG, "assets_action: details=$detailCount saved=$totalSaved")
                        Handler(Looper.getMainLooper()).post {
                            onResult(
                                if (detailCount == 0) "抓取失败：item_id 不存在或接口限流"
                                else "已保存 " + totalSaved + " 张到相册（共 " + detailCount + " 套）",
                            )
                        }
                    }.apply { isDaemon = true }.start()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
