#!/system/bin/sh
# 启动自检：把模块部署状态写到 /data/local/tmp，adb shell 可直接读（无需 root）。
# 目的：区分「模块没装上/没启用」和「装上了但 Zygisk 没加载 .so」。
LOG=/data/local/tmp/bilipnp_boot.log
MOD=/data/adb/modules/bilipnp_zygisk
HOST=tv.danmaku.bili
STATUS=/data/user/0/$HOST/files/bilipnp/status.txt
LAST=/data/local/tmp/bilipnp_last_desc.txt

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

# ---- 运行状态 -> KernelSU 模块页小字（2026-12-16） -----------------------------
# 模块在主进程 onHostReady 写 status.txt：OK <epoch> 运行正常 / ERR <epoch> <原因>。
# 这里轮询：B 站进程已启动但 status.txt 早于进程启动（本次没注入）→ 红叉；
# status 为 OK → 绿勾；ERR → 红叉；还没有任何状态 → 等待。
# 通过 ksud module config 的 override.description 动态覆盖 module.prop 的 description。
KS=$(command -v ksud 2>/dev/null)
[ -n "$KS" ] || KS=/data/adb/ksu/bin/ksud
export KSU_MODULE=bilipnp_zygisk
BASE="哔哩哔哩模块的 Zygisk 注入模式"

set_desc() {
  [ "$1" = "$(cat "$LAST" 2>/dev/null)" ] && return 0
  if [ -x "$KS" ]; then
    if "$KS" module config set override.description "$1" >/dev/null 2>&1; then
      echo "$1" > "$LAST" 2>/dev/null
      return 0
    fi
  fi
  return 1
}

status_loop() {
  while true; do
    word=""
    reason=""
    if [ -f "$STATUS" ]; then
      line=$(head -n 1 "$STATUS" 2>/dev/null)
      word=$(echo "$line" | cut -d' ' -f1)
      reason=$(echo "$line" | cut -d' ' -f3-)
    fi
    pid=$(pidof "$HOST" 2>/dev/null | awk '{print $1}')
    if [ -n "$pid" ] && [ -d "/proc/$pid" ]; then
      pstart=$(stat -c %Y "/proc/$pid" 2>/dev/null || echo 0)
      smtime=$(stat -c %Y "$STATUS" 2>/dev/null || echo 0)
      if [ "$smtime" -lt $((pstart - 3)) ]; then
        word="ERR"
        reason="本次启动未注入"
      fi
    fi
    if [ "$word" = "OK" ]; then
      set_desc "✅ $BASE · 运行正常"
    elif [ "$word" = "ERR" ]; then
      [ -n "$reason" ] || reason="注入异常"
      set_desc "❌ $BASE · $reason"
    else
      set_desc "⏳ $BASE · 等待哔哩哔哩启动"
    fi
    sleep 15
  done
}

(status_loop) >/dev/null 2>&1 &
exit 0
