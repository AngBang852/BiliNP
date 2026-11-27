package io.github.angbang852.testhost

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout

/**
 * 极简「宿主」测试 App：模拟 B 站点线路 → 跨应用启动模块播放器。
 *
 * 用途：在模拟器上验证「另一个 app 启动 UnlockPlayerActivity」的真实行为
 * （系统确认框 / 窗口显示 / 播放），不需要真机 B 站。
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun button(label: String, cls: String) {
            root.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    val i = Intent().apply {
                        setClassName("io.github.angbang852.bilipnp", cls)
                        putExtra("url", "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8")
                        putExtra("title", "宿主测试 第1集")
                        putExtra("keyword", "宿主测试")
                        putExtra("episode", 1)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { startActivity(i) }
                }
            })
        }

        button("点线路 → 启动播放器 Activity",
            "io.github.angbang852.bilipnp.ui.UnlockPlayerActivity")

        root.addView(Button(this).apply {
            text = "发广播 → PlayerCommandReceiver"
            setOnClickListener {
                val i = Intent("io.github.angbang852.bilipnp.PLAY").apply {
                    component = android.content.ComponentName(
                        "io.github.angbang852.bilipnp",
                        "io.github.angbang852.bilipnp.ui.PlayerCommandReceiver",
                    )
                    putExtra("url", "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8")
                    putExtra("title", "广播测试 第1集")
                    putExtra("keyword", "广播测试")
                    putExtra("episode", 1)
                }
                sendBroadcast(i)
            }
        })

        setContentView(root)
    }
}
