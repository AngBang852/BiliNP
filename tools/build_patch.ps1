# Build the BiliNP root-free patch native library (arm64-v8a) and stage it
# into app/src/main/jniLibs so the module APK ships it.
#
#   powershell -ExecutionPolicy Bypass -File tools\build_patch.ps1
#
# Output:
#   out\patch-arm64\libbilipnp_patch.so
#   app\src\main\jniLibs\arm64-v8a\libbilipnp_patch.so
#
# Note: this file must stay pure ASCII (Windows PowerShell 5.1 reads BOM-less .ps1 as ANSI).

[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$outDir = Join-Path $root 'out'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Find-Tool([string[]]$candidates, [string]$name) {
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return (Resolve-Path $c).Path }
    }
    throw "Cannot find $name. Checked: $($candidates -join '; ')"
}

$sdk = $env:ANDROID_SDK_ROOT
if (-not $sdk) { $sdk = $env:ANDROID_HOME }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }

$cmake = Find-Tool @(
    (Join-Path $sdk 'cmake\3.31.6\bin\cmake.exe'),
    (Join-Path $sdk 'cmake\3.30.5\bin\cmake.exe'),
    'C:\Program Files\CMake\bin\cmake.exe'
) 'cmake 3.28+'

$ninja = Find-Tool @(
    (Join-Path $env:LOCALAPPDATA 'Programs\Python\Python312\Scripts\ninja.exe'),
    (Join-Path $sdk 'cmake\3.31.6\bin\ninja.exe'),
    'C:\Program Files\CMake\bin\ninja.exe'
) 'ninja'

$ndk = Find-Tool @(
    (Join-Path $sdk 'ndk\27.2.12479018'),
    (Join-Path $sdk 'ndk\27.1.12297006'),
    (Join-Path $sdk 'ndk\26.1.10909125')
) 'Android NDK'

Write-Host "[1/2] cmake: $cmake"
Write-Host "      ndk  : $ndk"

$nativeBuild = Join-Path $outDir 'patch-arm64'
& $cmake -S (Join-Path $root 'patch-native') -B $nativeBuild -G Ninja `
    "-DCMAKE_MAKE_PROGRAM=$ninja" `
    "-DCMAKE_TOOLCHAIN_FILE=$ndk\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static `
    -DCMAKE_BUILD_TYPE=RelWithDebInfo | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'cmake configure failed' }

& $cmake --build $nativeBuild | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'native build failed' }

$lib = Join-Path $nativeBuild 'libbilipnp_patch.so'
if (-not (Test-Path $lib)) { throw "patch lib not found: $lib" }

$jniLibs = Join-Path $root 'app\src\main\jniLibs\arm64-v8a'
New-Item -ItemType Directory -Force -Path $jniLibs | Out-Null
Copy-Item -LiteralPath $lib -Destination (Join-Path $jniLibs 'libbilipnp_patch.so') -Force

Write-Host "[2/2] OK  $lib  ($([math]::Round((Get-Item $lib).Length / 1KB)) KB)"
Write-Host "      staged -> app\src\main\jniLibs\arm64-v8a\libbilipnp_patch.so"
