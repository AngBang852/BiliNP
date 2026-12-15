#!/system/bin/sh
# 启动自检：把模块部署状态写到 /data/local/tmp，adb shell 可直接读（无需 root）。
# 目的：区分「模块没装上/没启用」和「装上了但 Zygisk 没加载 .so」。
LOG=/data/local/tmp/bilipnp_boot.log
MOD=/data/adb/modules/bilipnp_zygisk

{
  echo "=== $(date) ==="
  echo "-- module dir --"
  ls -l "$MOD" 2>&1
  echo "-- zygisk dir --"
  ls -l "$MOD/zygisk" 2>&1
  echo "-- lib dir --"
  ls -l "$MOD/lib" 2>&1
  echo "-- apk --"
  ls -l "$MOD/module.apk" 2>&1
  echo "-- disable/remove markers --"
  ls -l "$MOD/disable" "$MOD/remove" "$MOD/update" 2>&1
  echo "-- zygisk props --"
  getprop 2>/dev/null | grep -iE 'zygisk|kernelsu|ksu' 2>&1
  echo
} >> "$LOG" 2>&1

exit 0
