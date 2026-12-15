cmake_minimum_required(VERSION 3.22)
project(bilipnp_zygisk LANGUAGES C CXX ASM)

# 哔哩NP · Zygisk 加载器（arm64-v8a）
#
# 依赖选择（2026-12-14 真机实测结论）：
#   · LSPlant：必须用 **master**（6.4 在 Android 16 上 Init 失败：它还在找
#     `DexFile.<init>(ByteBuffer[],ClassLoader,Element[])`，A16 已无此构造器；
#     master 对 sdk>=Oreo 直接跳过 OpenMemory 路径）。
#     用 NDK r29 + cmake 3.28+ 编成共享库（liblsplant.so），运行时 dlopen。
#   · Dobby：prefab 预编译静态库（纯 C 接口）。
#   · xz-embedded：静态编译，用于解 libart 的 .gnu_debugdata。
#
# STL 统一用 c++_shared：loader 与 liblsplant.so 必须共用同一份 libc++，
# 否则 std::function 跨 DSO 传递是未定义行为。运行时三件套一起装进模块 lib/ 目录。

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

get_filename_component(BILINP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(THIRD_PARTY "${BILINP_ROOT}/third_party")
set(LSPLANT_PREFAB "${THIRD_PARTY}/prebuilt/lsplant_master_prefab")

if (NOT EXISTS "${LSPLANT_PREFAB}/libs/android.arm64-v8a/liblsplant.so")
    message(FATAL_ERROR "缺少 LSPlant master prefab: ${LSPLANT_PREFAB}（用 tools/build_lsplant.ps1 构建）")
endif()

# ---- XZ Embedded（只解压 .gnu_debugdata）----
set(XZ_SRC "${THIRD_PARTY}/xz-embedded")
add_library(bilipnp_xz STATIC
    "${XZ_SRC}/linux/lib/xz/xz_crc32.c"
    "${XZ_SRC}/linux/lib/xz/xz_crc64.c"
    "${XZ_SRC}/linux/lib/xz/xz_sha256.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_lzma2.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_stream.c"
    "${XZ_SRC}/linux/lib/xz/xz_dec_bcj.c")
target_include_directories(bilipnp_xz PUBLIC
    "${XZ_SRC}/linux/include/linux" "${XZ_SRC}/userspace")
target_compile_definitions(bilipnp_xz PUBLIC
    XZ_DEC_SINGLE XZ_USE_CRC64 XZ_USE_SHA256 XZ_DEC_ARM64)

# ---- Dobby（静态内联 hook）----
# 用 prefab 预编译的 libdobby.a（纯 C 接口，无 STL 依赖）：Dobby 上游 master 在 NDK 27
# 上编不过（core/arch/Cpu.h 路径与 OSMemory 声明都变了），不值得为它做移植。
set(DOBBY_PREFAB "${THIRD_PARTY}/prebuilt/dobby_prefab")
add_library(dobby_static STATIC IMPORTED)
set_target_properties(dobby_static PROPERTIES
    IMPORTED_LOCATION "${DOBBY_PREFAB}/libs/android.arm64-v8a/libdobby.a"
    INTERFACE_INCLUDE_DIRECTORIES "${DOBBY_PREFAB}/include")

# ---- 加载器本体 ----
add_library(bilipnp_zygisk SHARED
    src/loader.cpp
    src/payload.cpp
    src/elf_symbols.cpp
    src/art.cpp
    src/selftest_jni.cpp)
target_include_directories(bilipnp_zygisk PRIVATE
    src
    "${THIRD_PARTY}"
    "${LSPLANT_PREFAB}/include"
    "${THIRD_PARTY}/dobby/include")
target_compile_definitions(bilipnp_zygisk PRIVATE BILINP_TAG="BiliNPZ")
target_link_libraries(bilipnp_zygisk PRIVATE dobby_static bilipnp_xz log z dl m)
target_link_options(bilipnp_zygisk PRIVATE
    "-Wl,--exclude-libs,ALL" "-Wl,--no-undefined"
    # libc++_shared.so / liblsplant.so 都在模块 lib/ 目录，loader 在 zygisk/ 目录
    "-Wl,-rpath,\$ORIGIN/../lib")

# 供打包脚本取用：加载器 + 它 dlopen 的 LSPlant 运行时。
set(BILINP_LOADER_OUTPUT "${CMAKE_BINARY_DIR}/libbilipnp_zygisk.so" PARENT_SCOPE)
message(STATUS "BiliNP loader: ${BILINP_LOADER_OUTPUT}")

# 可选：真机符号解析自测（不参与模块打包）
option(BILINP_BUILD_SELFTEST "Build the libart symbol resolver self-test binary" OFF)
if (BILINP_BUILD_SELFTEST)
    add_executable(bilinp_symbol_selftest src/selftest.cpp src/elf_symbols.cpp)
    target_include_directories(bilinp_symbol_selftest PRIVATE src)
    target_link_libraries(bilinp_symbol_selftest PRIVATE bilipnp_xz log dl)
endif()