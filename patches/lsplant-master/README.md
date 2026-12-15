# patches

## lsplant-master/lsplant.cc

BiliNP 对 LSPlant master 的 Android 16 适配（覆盖 `third_party/lsplant-master/lsplant/src/main/jni/lsplant.cc` 后再按
`tools/build_lsplant.ps1` 构建 `liblsplant.so`）：

- Android 16 (SDK 36) 移除了私有构造器 `DexFile.<init>(ByteBuffer[], ClassLoader, Element[])`：
  Init 阶段找不到时只记 LOGW 并清理 pending exception（不再 return false）；`DexFile.loadClass` 同理降级。
- 新增 InMemoryDexClassLoader 分支：生成 hooker dex 后 mmap 一份永久保留的只读缓冲，用
  `dalvik/system/InMemoryDexClassLoader(ByteBuffer, ClassLoader)` 加载并 `loadClass(generated_class_name)`；
  返回局部引用（与原 `DexFile.loadClass` 路径一致）。
