#!/sbin/sh
#
# 哔哩NP · Zygisk 模块安装脚本
#
# 支持两种包形态（本脚本自动识别）：
#   A. 独立模块包 out/bilipnp-zygisk.zip —— 内含 module.apk 条目
#   B. **APK 双格式** out/bilipnp-zygisk.apk（改名 .zip 刷入）——
#      APK 自己就是模块包，模块运行时用的 APK 直接从 $ZIPFILE 复制，
#      不再额外打一份 module.apk（省 24MB，与 WeKit 的做法一致）。
#
# 为什么列一份白名单而不是整包解压：
#   SKIPUNZIP=1 ⇒ 每个需要的条目都得显式 unzip，漏一个模块就是残的。
#   2026-12-14 真机事故：lib/libc++_shared.so 漏在清单外，loader 的
#   DT_NEEDED 找不到依赖，Zygisk 直接加载失败、日志一片空白。

SKIPUNZIP=1
# KernelSU 热安装：模块文件（module.apk / webroot）可直接替换，不必重启。
# 新 module.apk 在下一次 B 站进程启动时被 Zygisk loader 读取。
export MODULE_HOT_INSTALL_REQUEST=true

if [ "$BOOTMODE" = true ] && [ -n "$KSU" ]; then
  ui_print "- 正在通过 KernelSU 安装"
elif [ "$BOOTMODE" = true ] && [ -n "$APATCH" ]; then
  ui_print "- 正在通过 APatch 安装"
elif [ "$BOOTMODE" = true ] && [ -n "$MAGISK_VER_CODE" ]; then
  ui_print "- 正在通过 Magisk 安装"
else
  abort "! 请通过 Root 管理器应用安装"
fi

[ "$ARCH" = arm64 ] || abort "! 目前只支持 arm64: $ARCH"
unzip -t "$ZIPFILE" >/dev/null 2>&1 || abort "! 模块包已损坏 / Corrupt zip"

for entry in module.prop customize.sh uninstall.sh service.sh \
  META-INF/com/google/android/update-binary META-INF/com/google/android/updater-script \
  zygisk/arm64-v8a.so lib/liblsplant.so webroot/index.html
do
  unzip -o "$ZIPFILE" "$entry" -d "$MODPATH" >/dev/null || abort "! 解压失败: $entry"
done

# 模块 APK：包内自带 module.apk 就用它，否则认为 $ZIPFILE 自己就是 APK。
if unzip -l "$ZIPFILE" 2>/dev/null | grep -q ' module\.apk$'; then
  unzip -o "$ZIPFILE" module.apk -d "$MODPATH" >/dev/null || abort "! 解压失败: module.apk"
  ui_print "- 使用包内 module.apk"
else
  cp -f "$ZIPFILE" "$MODPATH/module.apk" || abort "! 无法从 APK 自身复制出 module.apk"
  ui_print "- APK 双格式：已从包自身取模块 APK"
fi

set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644
set_perm_recursive "$MODPATH/lib" 0 0 0755 0644
set_perm_recursive "$MODPATH/webroot" 0 0 0755 0644
set_perm "$MODPATH/module.apk" 0 0 0644
set_perm "$MODPATH/module.prop" 0 0 0644
set_perm "$MODPATH/customize.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755

# 记录来源形态，卸载/排障时能看出当初刷的是哪种包
echo "layout=$([ -f "$MODPATH/module.apk" ] && echo apk-embed)" > "$MODPATH/install-layout.txt"

ui_print "- 安装完成：重启后由 Zygisk 注入 tv.danmaku.bili"
ui_print "- 注意：请同时在 LSPosed 作用域里关闭「哔哩NP」，避免双份注入"
