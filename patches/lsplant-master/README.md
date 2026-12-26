# patches

## lsplant-master

BiliNP 对 LSPlant master 的 Android 16 适配。基线固定为上游提交
`40cb19489f4bc2fae19907d7f924d6f58869e0a1`；该提交的 `lsplant/src/main/jni`
与本地快照逐文件核对，只有下面 3 个文件不同：

- `lsplant.cc`：Android 16 (SDK 36) 移除私有 `DexFile.<init>` 后，改用
  `InMemoryDexClassLoader` 加载 hooker dex；同步保留上游的其它修复。
- `art/runtime/class_linker.cxx`：BiliNP 的 Android 16/17 兼容修改。
- `art/runtime/instrumentation.cxx`：BiliNP 的 Android 16/17 兼容修改。

重建流程：

```powershell
powershell -ExecutionPolicy Bypass -File tools\fetch_native_sources.ps1
powershell -ExecutionPolicy Bypass -File zygisk-native\fetch-prebuilt.ps1
powershell -ExecutionPolicy Bypass -File tools\build_lsplant.ps1
```

`fetch_native_sources.ps1` 会按固定提交检出 LSPlant / Dobby / xz-embedded，并把本目录下
的 3 个 overlay 覆盖到 `third_party/lsplant-master/lsplant/src/main/jni/`；`build_lsplant.ps1`
再生成 `third_party/prebuilt/lsplant_master_prefab` 与 `app/src/main/jniLibs/arm64-v8a/liblsplant.so`。
