package com.bilipnp.app.feature.sponsor

/**
 * 面向用户的失败文案表（**纯函数、零 Android 依赖**，因此 JVM 单测可以直打）。
 *
 * 起因：早先 `fetchContribution` 的失败分支写成 `"拉取失败：${e.javaClass.simpleName}"`，
 * 于是用户会看到「拉取失败：IllegalStateException」这种把实现细节甩给用户的话
 * （批次8 第五段对抗审查 F11）。类名留给日志，用户只看人话。
 */
internal object SponsorMessages {

    fun failureText(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            e is java.io.IOException -> "拉取失败：网络不可达或超时"
            msg.contains("unavailable", ignoreCase = true) -> "拉取失败：服务端未返回该账号的数据"
            e is IllegalStateException -> "拉取失败：服务端返回异常"
            else -> "拉取失败：未知错误"
        }
    }
}
