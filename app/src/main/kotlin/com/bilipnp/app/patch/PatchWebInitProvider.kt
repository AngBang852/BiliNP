package com.bilipnp.app.patch

/**
 * :web 子进程的启动入口。
 *
 * ContentProvider 只在其声明的进程中实例化，而 ProcessPolicy 在 `:web` 里仍放行
 * compat/entry 两个 feature（EVA3 图文修复等）。所以补丁版 manifest 额外声明一条
 * `android:process=":web"` 的 provider —— 用独立子类避免两条 provider 组件同名。
 */
class PatchWebInitProvider : PatchInitProvider()
