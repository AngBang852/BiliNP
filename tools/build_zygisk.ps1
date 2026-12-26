# Build the BiliNP Zygisk module package.
#
#   powershell -ExecutionPolicy Bypass -File tools\build_zygisk.ps1
#   powershell -ExecutionPolicy Bypass -File tools\build_zygisk.ps1 -SkipNative
#   powershell -ExecutionPolicy Bypass -File tools\build_zygisk.ps1 -SkipNative -SkipApk
#
# Outputs:
#   out\bilipnp-zygisk.zip   ??????module.prop + zygisk/ + lib/ + module.apk?
#   out\bilipnp-zygisk.apk   **???**????????? APK ????? .zip ????
#
# ???? zygisk\customize.sh ??????????
#   ??? module.apk ?????????? APK????? $ZIPFILE ?????

[CmdletBinding()]
param(
    [switch]$SkipNative,
    [switch]$SkipApk,
    [switch]$Release,
    [switch]$SkipApkModule,
    [switch]$SkipZip
)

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

function ConvertFrom-PropEscapes([string]$s) {
    if (-not $s) { return '' }
    $out = [regex]::Replace($s, '\\u([0-9a-fA-F]{4})', { param($m) [char][Convert]::ToInt32($m.Groups[1].Value, 16) })
    return $out.Replace('\:', ':').Replace('\\', '\')
}

function Get-ReleaseSigning {
    $lp = Join-Path $root 'local.properties'
    if (-not (Test-Path -LiteralPath $lp)) { throw 'local.properties not found' }
    $p = @{}
    foreach ($line in [System.IO.File]::ReadAllLines($lp, [System.Text.Encoding]::UTF8)) {
        if ($line -match '^\s*([^#=]+)=(.*)$') { $p[$matches[1].Trim()] = $matches[2].Trim() }
    }
    $ks = ConvertFrom-PropEscapes ([string]$p['bilipnp.storeFile'])
    $alias = [string]$p['bilipnp.keyAlias']
    $ksPass = ConvertFrom-PropEscapes ([string]$p['bilipnp.storePassword'])
    $keyPass = ConvertFrom-PropEscapes ([string]$p['bilipnp.keyPassword'])
    if (-not $ks -or -not (Test-Path -LiteralPath $ks)) { throw "release keystore not found: $ks" }
    return @{ ks = $ks; alias = $alias; ksPass = $ksPass; keyPass = $keyPass }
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
# 优先 NDK r29（与 LSPlant master 同工具链）。cmake 3.31.6 在 NDK 路径含非 ASCII 时会崩
# （STATUS_STACK_BUFFER_OVERRUN），所以经 %TEMP% 下的 ASCII junction 使用它。
$r29 = Join-Path $root 'out\ndk-r29'
if (Test-Path (Join-Path $r29 'build\cmake\android.toolchain.cmake')) {
    $ndkLink = Join-Path $env:TEMP 'bilipnp-ndk-r29'
    if (-not (Test-Path $ndkLink)) {
        cmd /c "mklink /J `"$ndkLink`" `"$r29`"" | Out-Null
    }
    if (Test-Path $ndkLink) { $ndk = $ndkLink }
}

Write-Host "[1/4] cmake: $cmake"
Write-Host "      ndk  : $ndk"

$nativeBuild = Join-Path $outDir 'zygisk-arm64-r29'
# 2026-12-15：loader 与 LSPlant master 必须共用同一套 libc++（vendored n30 头 + NDK r29
# 的 libc++_static.a），否则 lsplant::v2::Init 跨 DSO 调 std::function 时 SIGBUS。
$cxxInc = Join-Path $root 'third_party\prebuilt\libcxx_n30_prefab\prefab\modules\cxx\include'
$cxxLibs = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android'
$cxxStatic = Join-Path $cxxLibs 'libc++_static.a'
if (-not (Test-Path $cxxInc) -or -not (Test-Path $cxxStatic)) {
    throw "vendored libcxx prefab / NDK r29 static libs not found (cxxInc=$cxxInc cxxStatic=$cxxStatic)"
}
$cxxUnwind = Join-Path $cxxLibs 'libunwind.a'
if (-not (Test-Path $cxxUnwind)) {
    $found = Get-ChildItem (Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\lib\clang') -Recurse -Filter 'libunwind.a' -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match 'aarch64' } | Select-Object -First 1
    if ($found) { $cxxUnwind = $found.FullName }
}
if (-not (Test-Path $cxxUnwind)) { throw "libunwind.a not found under $ndk" }
if (-not $SkipNative) {
    Write-Host '[2/4] building zygisk loader (arm64-v8a)'
    & $cmake -S (Join-Path $root 'zygisk-native') -B $nativeBuild -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$ninja" `
        "-DCMAKE_TOOLCHAIN_FILE=$ndk\build\cmake\android.toolchain.cmake" `
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=none `
        "-DBILINP_CXX_INCLUDE=$cxxInc" `
        "-DBILINP_CXX_STATIC=$cxxStatic" `
        "-DBILINP_CXXABI_STATIC=$(Join-Path $cxxLibs 'libc++abi.a')" `
        "-DBILINP_CXX_UNWIND_STATIC=$cxxUnwind" `
        -DCMAKE_BUILD_TYPE=RelWithDebInfo | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'cmake configure failed' }
    & $cmake --build $nativeBuild | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'native build failed' }
} else {
    Write-Host '[2/4] skipped native build'
}

# Root-free patch mode native entry (PatchNative.nativeInit). Its output is staged into
# app/src/main/jniLibs/arm64-v8a and later copied into the patched host APK by the patcher.
if (-not $SkipNative) {
    Write-Host '[2b/4] building root-free patch native library (arm64-v8a)'
    & powershell -ExecutionPolicy Bypass -File (Join-Path $root 'tools\build_patch.ps1') | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'patch native build failed' }
}

$loader = Join-Path $nativeBuild 'libbilipnp_zygisk.so'
if (-not (Test-Path $loader)) { throw "loader not found: $loader" }

$lsplant = Join-Path $root 'third_party\prebuilt\lsplant_master_prefab\libs\android.arm64-v8a\liblsplant.so'
if (-not (Test-Path $lsplant)) { throw "liblsplant.so not found: $lsplant" }

# ???Zygisk Next ?????? linker ???? .so?????????
# ?? libc++_shared.so ??? DT_NEEDED ???? "not preloaded" ?????
# ?? loader ? c++_static?LSPlant ? standalone??? libc++??

# The debug APK also carries the loader and LSPlant so the self-test broadcast can
# dlopen them inside the module app process (no reboot required).
$jniLibs = Join-Path $root 'app\src\main\jniLibs\arm64-v8a'
New-Item -ItemType Directory -Force -Path $jniLibs | Out-Null
Copy-Item -LiteralPath $loader -Destination (Join-Path $jniLibs 'libbilipnp_zygisk.so') -Force
Copy-Item -LiteralPath $lsplant -Destination (Join-Path $jniLibs 'liblsplant.so') -Force

$apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
if ($Release) { $apk = Join-Path $root 'app\build\outputs\apk\release\app-release.apk' }
if (-not $SkipApk) {
    Write-Host '[3/4] building app apk'
    Push-Location $root
    try {
        if ($Release) { & .\gradlew.bat :app:assembleRelease | Out-Host }
        else { & .\gradlew.bat :app:assembleDebug | Out-Host }
        if ($LASTEXITCODE -ne 0) { throw 'gradle build failed' }
    } finally { Pop-Location }
} else {
    Write-Host '[3/4] skipped apk build'
}
if (-not (Test-Path $apk)) { throw "apk not found: $apk" }

# 2026-12-25：-SkipZip 只出「二合一 APK」（out\bilipnp-zygisk.apk），不动 out\bilipnp-zygisk.zip。
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (-not $SkipZip) {
Write-Host '[4/4] packaging module zip'
$zipPath = Join-Path $outDir 'bilipnp-zygisk.zip'
if (Test-Path $zipPath) { Remove-Item -LiteralPath $zipPath -Force }

$zip = [System.IO.Compression.ZipFile]::Open($zipPath, 'Create')
try {
    function Add-Entry([string]$name, [string]$path) {
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $path, $name, [System.IO.Compression.CompressionLevel]::Optimal)
    }
    $tpl = Join-Path $root 'zygisk'
    Add-Entry 'module.prop' (Join-Path $tpl 'module.prop')
    Add-Entry 'customize.sh' (Join-Path $tpl 'customize.sh')
    Add-Entry 'uninstall.sh' (Join-Path $tpl 'uninstall.sh')
    Add-Entry 'service.sh' (Join-Path $tpl 'service.sh')
    Add-Entry 'META-INF/com/google/android/update-binary' (Join-Path $tpl 'META-INF\com\google\android\update-binary')
    Add-Entry 'META-INF/com/google/android/updater-script' (Join-Path $tpl 'META-INF\com\google\android\updater-script')
    Add-Entry 'zygisk/arm64-v8a.so' $loader
    Add-Entry 'lib/liblsplant.so' $lsplant
    Add-Entry 'webroot/index.html' (Join-Path $tpl 'webroot\index.html')
    Add-Entry 'module.apk' $apk
} finally { $zip.Dispose() }

$size = (Get-Item $zipPath).Length

# ?????????? zip ?????SKIPUNZIP=1????????????????
# 2026-12-14 ?????lib/libc++_shared.so ?? customize.sh ??????
# loader ? DT_NEEDED ??????Zygisk ??????????????
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$customizePath = [System.IO.Path]::Combine($scriptDir, '..', 'zygisk', 'customize.sh')
if (-not (Test-Path -LiteralPath $customizePath)) { throw "customize.sh not found: $customizePath" }
$customize = [System.IO.File]::ReadAllText($customizePath)
$missing = @()
$zipCheck = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
try {
    foreach ($e in $zipCheck.Entries) {
        if ([string]::IsNullOrEmpty($e.FullName)) { continue }
        if (-not $customize.Contains($e.FullName)) { $missing += $e.FullName }
    }
} finally { $zipCheck.Dispose() }
if ($missing.Count -gt 0) {
    throw "customize.sh (len=$($customize.Length)) missing entries: $($missing -join ', ')"
}
Write-Host ''
Write-Host "OK  $zipPath  ($([math]::Round($size / 1MB, 2)) MB)"
Write-Host "    loader : $([math]::Round((Get-Item $loader).Length / 1KB)) KB"
Write-Host "    apk    : $([math]::Round((Get-Item $apk).Length / 1MB, 2)) MB"
}

# ---- dual-format APK (2026-12-14) ---------------------------------------------
#
# Goal: the module APK itself can be renamed to .zip and flashed (same as WeKit).
#
# Adding entries to an already-signed APK breaks the v2/v3 signature block, so the
# order is: append entries -> zipalign -> apksigner re-sign (v1+v2+v3).
# customize.sh handles "no module.apk inside": it copies $ZIPFILE itself.
#   2. zipalign?4 ???????????????
#   3. apksigner ???v1+v2+v3?
# ??????????? module.apk???????????? $ZIPFILE ?????
if (-not $SkipApkModule) {
    Write-Host ''
    Write-Host '[5/5] building dual-format APK (rename to .zip and flash)'
    $apkOut = Join-Path $outDir 'bilipnp-zygisk.apk'
    if ($Release) {
        $versionName = ''
        $gradleFile = Join-Path $root 'app\build.gradle.kts'
        foreach ($line in [System.IO.File]::ReadAllLines($gradleFile, [System.Text.Encoding]::UTF8)) {
            if ($line -match 'versionName\s*=\s*"([^"]+)"') { $versionName = $matches[1]; break }
        }
        if ($versionName) { $apkOut = Join-Path $outDir ("BiliNP-$versionName.apk") }
    }
    $unaligned = Join-Path $outDir 'bilipnp-zygisk-unaligned.apk'
    if (Test-Path $apkOut) { Remove-Item -LiteralPath $apkOut -Force }
    if (Test-Path $unaligned) { Remove-Item -LiteralPath $unaligned -Force }

    Copy-Item -LiteralPath $apk -Destination $unaligned -Force

    # ??????? APK ???????????? dex/?????
    $ms = [System.IO.File]::Open($unaligned, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    $apkZip = New-Object System.IO.Compression.ZipArchive(
        $ms, [System.IO.Compression.ZipArchiveMode]::Update, $true)
    try {
        function Add-ApkEntry([string]$name, [string]$path) {
            $entry = $apkZip.CreateEntry($name, [System.IO.Compression.CompressionLevel]::Optimal)
            $out = $entry.Open()
            $in = [System.IO.File]::OpenRead($path)
            try { $in.CopyTo($out) } finally { $in.Dispose(); $out.Dispose() }
        }
        $tpl2 = Join-Path $root 'zygisk'
        Add-ApkEntry 'module.prop' (Join-Path $tpl2 'module.prop')
        Add-ApkEntry 'customize.sh' (Join-Path $tpl2 'customize.sh')
        Add-ApkEntry 'uninstall.sh' (Join-Path $tpl2 'uninstall.sh')
        Add-ApkEntry 'service.sh' (Join-Path $tpl2 'service.sh')
        Add-ApkEntry 'META-INF/com/google/android/update-binary' (Join-Path $tpl2 'META-INF\com\google\android\update-binary')
        Add-ApkEntry 'META-INF/com/google/android/updater-script' (Join-Path $tpl2 'META-INF\com\google\android\updater-script')
        Add-ApkEntry 'zygisk/arm64-v8a.so' $loader
        Add-ApkEntry 'lib/liblsplant.so' $lsplant
        Add-ApkEntry 'webroot/index.html' (Join-Path $tpl2 'webroot\index.html')
    } finally { $apkZip.Dispose(); $ms.Dispose() }

    # build-tools???????????zipalign / apksigner ???
    $buildTools = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
        Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
    if ($null -eq $buildTools) { throw "no build-tools under $sdk\build-tools" }
    $zipalign = Join-Path $buildTools.FullName 'zipalign.exe'
    $apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
    if (-not (Test-Path $zipalign)) { throw "zipalign not found: $zipalign" }
    if (-not (Test-Path $apksigner)) { throw "apksigner not found: $apksigner" }

    & $zipalign -f -p 4 $unaligned $apkOut | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

    if ($Release) {
        $sign = Get-ReleaseSigning
        $env:BILIPNP_KS_PASS = $sign.ksPass
        $env:BILIPNP_KEY_PASS = $sign.keyPass
        try {
            & $apksigner sign --ks $sign.ks --ks-pass env:BILIPNP_KS_PASS `
                --key-pass env:BILIPNP_KEY_PASS --ks-key-alias $sign.alias $apkOut | Out-Host
            if ($LASTEXITCODE -ne 0) { throw 'apksigner release sign failed' }
        } finally {
            Remove-Item Env:BILIPNP_KS_PASS -ErrorAction SilentlyContinue
            Remove-Item Env:BILIPNP_KEY_PASS -ErrorAction SilentlyContinue
        }
    } else {
        $ks = Join-Path $env:USERPROFILE '.android\debug.keystore'
        if (-not (Test-Path $ks)) { throw "debug keystore not found: $ks" }
        & $apksigner sign --ks $ks --ks-pass pass:android --key-pass pass:android `
            --ks-key-alias androiddebugkey $apkOut | Out-Host
        if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }
    }

    Remove-Item -LiteralPath $unaligned -Force
    $apkSize = (Get-Item $apkOut).Length
    Write-Host ''
    Write-Host "OK  $apkOut  ($([math]::Round($apkSize / 1MB, 2)) MB)"
    Write-Host '    rename to .zip and flash, or install as a normal APK.'
}
Write-Host ''
Write-Host 'Install: root manager -> install module zip -> reboot.'
Write-Host 'Verify : adb logcat | findstr BiliNPZ'
Write-Host '         expect: "entry invoked" -> "registered api_version" -> "lsplant initialized" -> "ZygiskEntry.init completed"'
