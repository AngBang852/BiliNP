#!/system/bin/sh

# 卸载只清理本模块的运行时残留，不碰宿主数据与模块 App 的配置。
rm -rf /data/adb/bilipnp_zygisk 2>/dev/null || true
