cmake_minimum_required(VERSION 3.22)
project(bilipnp_patch LANGUAGES C CXX ASM)

# 哔哩NP · 免 root 打包模式原生库（arm64-v8a）
#
# 复用 zygisk-native 的 art.cpp / elf_symbols.cpp（LSPlant 桥 + libart 符号解析），
# 只新增 patch_jni.cpp 这个入口。依赖与 zygisk loader 完全一致：
#   · LSPlant master prefab（支持 Android 16/17；6.0/6.4 在 Android 16 上有 Class::SetStatus
#     装钩竞态与 Init 失败问题，见 docs/技术-反重打包机制与共存可行性.md）
#     静态链接 libc++（DT_NEEDED 只有系统库，patch 模式不必注入 libc++_shared.so）。
#   · Dobby 1.2 预编译静态库
#   · xz-embedded（解 libart 的 .gnu_debugdata）
# STL 用 c++_static（与 loader 相同；liblsplant.so 的 DT_NEEDED 只有系统库，无 libc++_shared 依赖）。
#
# 产物：libbilipnp_patch.so → 由 tools/build_patch.ps1 复制到 app/src/main/jniLibs/arm64-v8a/，
# 打包器再从模块 APK 里取出注入到目标 APK 的 lib/arm64-v8a/。

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

get_filename_component(BILINP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(ZYGISK_NATIVE "${BILINP_ROOT}/zygisk-native")
set(THIRD_PARTY "${BILINP_ROOT}/third_party")
set(LSPLANT_PREFAB "${THIRD_PARTY}/prebuilt/lsplant_master_prefab")

if (NOT EXISTS "${LSPLANT_PREFAB}/libs/android.arm64-v8a/liblsplant.so")
    message(FATAL_ERROR "缺少 LSPlant master prefab: ${LSPLANT_PREFAB}（用 tools/build_lsplant.ps1 构建）")
endif()

# ---- XZ Embedded（只解压 .gnu_debugdata）----
set(XZ_SRC "${THIRD_PARTY}/xz-embedded")
add_library(bilipnp_patch_xz STATIC
    "${XZ_SRC}/linux/lib/xz/xz_crc32.c"
    "${XZ_SRC}/linux/lib/xz/xz_crc64.c"
    "${XZ_SRC}/linux/lib/xz/xz_sha256.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_lzma2.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_stream.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_bcj.c")
target_include_directories(bilipnp_patch_xz PUBLIC
    "${XZ_SRC}/linux/include/linux" "${XZ_SRC}/userspace")
target_compile_definitions(bilipnp_patch_xz PUBLIC
    XZ_DEC_SINGLE XZ_USE_CRC64 XZ_USE_SHA256 XZ_DEC_ARM64)

# ---- Dobby（静态内联 hook）----
set(DOBBY_PREFAB "${THIRD_PARTY}/prebuilt/dobby_prefab")
add_library(dobby_static STATIC IMPORTED)
set_target_properties(dobby_static PROPERTIES
    IMPORTED_LOCATION "${DOBBY_PREFAB}/libs/android.arm64-v8a/libdobby.a"
    INTERFACE_INCLUDE_DIRECTORIES "${DOBBY_PREFAB}/include")

# ---- 补丁模式原生库 ----
add_library(bilipnp_patch SHARED
    src/patch_jni.cpp
    "${ZYGISK_NATIVE}/src/art.cpp"
    "${ZYGISK_NATIVE}/src/elf_symbols.cpp")
target_include_directories(bilipnp_patch PRIVATE
    "${ZYGISK_NATIVE}/src"
    "${THIRD_PARTY}"
    "${LSPLANT_PREFAB}/include"
    "${THIRD_PARTY}/dobby/include")
target_compile_definitions(bilipnp_patch PRIVATE BILINP_TAG="BiliNP-Patch")
target_link_libraries(bilipnp_patch PRIVATE dobby_static bilipnp_patch_xz log z dl m)
target_link_options(bilipnp_patch PRIVATE "-Wl,--exclude-libs,ALL" "-Wl,--no-undefined")
