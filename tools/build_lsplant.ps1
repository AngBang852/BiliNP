# Build LSPlant (master snapshot, with BiliNP's Android 16 fixes) as liblsplant.so (arm64-v8a).
#
# Why this custom script:
#   - Android 16 (SDK 36) removed DexFile.<init>(ByteBuffer[], ClassLoader, Element[]); stock LSPlant
#     fails Init on Android 16, so third_party/lsplant-master lsplant.cc is patched to load the
#     generated hooker dex through InMemoryDexClassLoader.
#   - LSPlant sources use C++23 standard modules ("import std;"); they need the module-aware libcxx
#     prefab (org.lsposed.libcxx:libcxx 30.0.16248370), vendored at third_party/prebuilt/libcxx_n30_prefab.
#   - cmake 3.31.6 crashes when the NDK path contains non-ASCII characters -> work in %TEMP% ASCII
#     paths with a junction pointing at the NDK.
#   - The vendored libcxx headers call std::__ndk1::__hash_memory (absent in NDK r29 libc++_static),
#     so a tiny FNV shim is compiled in (shim_ndk1.cpp).
#
# Output: third_party/prebuilt/lsplant_master_prefab/{include,libs/android.arm64-v8a/liblsplant.so}
#         app/src/main/jniLibs/arm64-v8a/liblsplant.so

[CmdletBinding()]
param(
    [string]$Ndk
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$repoSrc = Join-Path $root 'third_party\lsplant-master\lsplant\src\main\jni'
$cxxRoot = Join-Path $root 'third_party\prebuilt\libcxx_n30_prefab\prefab'

if (-not (Test-Path $repoSrc)) { throw "LSPlant source not found: $repoSrc" }
if (-not (Test-Path (Join-Path $cxxRoot 'modules\cxx\include\prefab\cmake-config.cmake'))) {
    throw "vendored libcxx prefab not found: $cxxRoot"
}
if (-not $Ndk -or -not (Test-Path (Join-Path $Ndk 'build\cmake\android.toolchain.cmake'))) {
    $Ndk = Join-Path $root 'out\ndk-r29'
}
if (-not (Test-Path (Join-Path $Ndk 'build\cmake\android.toolchain.cmake'))) { throw 'NDK r29 not found' }

$sdk = $env:ANDROID_SDK_ROOT
if (-not $sdk) { $sdk = $env:ANDROID_HOME }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$cmake = Join-Path $sdk 'cmake\3.31.6\bin\cmake.exe'
$ninja = Join-Path $env:LOCALAPPDATA 'Programs\Python\Python312\Scripts\ninja.exe'
if (-not (Test-Path $cmake)) { throw "cmake not found: $cmake" }
if (-not (Test-Path $ninja)) { throw "ninja not found: $ninja" }

# ASCII-only work directory.
$work = Join-Path $env:TEMP 'bilipnp-lsplant-build'
$src = Join-Path $work 'src'
$build = Join-Path $work 'build'
$ndkLink = Join-Path $work 'ndk'
$cxxLink = Join-Path $work 'cxx'
$cxxDir = Join-Path $work 'cxx-config'
New-Item -ItemType Directory -Force -Path $work, $src, $cxxDir | Out-Null

if (-not (Test-Path $ndkLink)) {
    cmd /c "mklink /J `"$ndkLink`" `"$Ndk`"" | Out-Null
}
if (-not (Test-Path $cxxLink)) {
    cmd /c "mklink /J `"$cxxLink`" `"$cxxRoot`"" | Out-Null
}

Copy-Item (Join-Path $repoSrc '*') $src -Recurse -Force

$shim = @'
#include <cstddef>
#include <cstdint>
namespace std { inline namespace __ndk1 {
size_t __hash_memory(const void* p, size_t n) noexcept {
    const unsigned char* b = (const unsigned char*)p;
    uint64_t h = 1469598103934665603ULL;
    for (size_t i = 0; i < n; ++i) { h ^= b[i]; h *= 1099511628211ULL; }
    h ^= (uint64_t)n;
    return (size_t)h;
}
}}
'@
Set-Content -Path (Join-Path $src 'shim_ndk1.cpp') -Value $shim -Encoding Ascii

$cm = Join-Path $src 'CMakeLists.txt'
$t = Get-Content $cm -Raw
if ($t -notmatch 'shim_ndk1') {
    $t = $t.Replace('set(SOURCES lsplant.cc)', 'set(SOURCES lsplant.cc shim_ndk1.cpp)')
    Set-Content -Path $cm -Value $t -Encoding Ascii -NoNewline
}

$cxx = ($cxxLink -replace '\\', '/')
$libs = (Join-Path $ndkLink 'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android') -replace '\\', '/'
$cfg = @"
add_library(cxx::cxx INTERFACE IMPORTED)
set_target_properties(cxx::cxx PROPERTIES
    INTERFACE_INCLUDE_DIRECTORIES "$cxx/modules/cxx/include")
set_property(TARGET cxx::cxx APPEND PROPERTY INTERFACE_LINK_LIBRARIES "$libs/libc++_static.a" "$libs/libc++abi.a")
include("$cxx/modules/cxx/include/prefab/cmake-config.cmake")
"@
Set-Content -Path (Join-Path $cxxDir 'cxxConfig.cmake') -Value $cfg -Encoding Ascii

Write-Host "[1/2] configure LSPlant master"
& $cmake -S $src -B $build -G Ninja `
    "-DCMAKE_MAKE_PROGRAM=$ninja" `
    "-DCMAKE_TOOLCHAIN_FILE=$ndkLink\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=none `
    -DLSPLANT_STANDALONE=ON -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
    -DCMAKE_BUILD_TYPE=Release "-Dcxx_DIR=$cxxDir" `
    '-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-rpath,$ORIGIN' | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'cmake configure failed' }

Write-Host "[2/2] build liblsplant.so"
& $cmake --build $build --target lsplant | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'lsplant build failed' }

$dest = Join-Path $root 'third_party\prebuilt\lsplant_master_prefab'
$destLib = Join-Path $dest 'libs\android.arm64-v8a'
New-Item -ItemType Directory -Force -Path $destLib | Out-Null
Copy-Item (Join-Path $build 'liblsplant.so') (Join-Path $destLib 'liblsplant.so') -Force
Copy-Item (Join-Path $repoSrc 'include') $dest -Recurse -Force

$jni = Join-Path $root 'app\src\main\jniLibs\arm64-v8a'
New-Item -ItemType Directory -Force -Path $jni | Out-Null
Copy-Item (Join-Path $build 'liblsplant.so') (Join-Path $jni 'liblsplant.so') -Force

Get-ChildItem $destLib | ForEach-Object { Write-Host ("  {0}  {1}" -f $_.Name, $_.Length) }
Write-Host ("staged -> {0}" -f (Join-Path $jni 'liblsplant.so'))
