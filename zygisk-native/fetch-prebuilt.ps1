# Fetch pinned prebuilt native dependencies and verify that the LSPlant master prefab exists.
#
# LSPlant master is a custom Android 16 build (see tools/build_lsplant.ps1) and is NOT
# the Maven 6.4 artifact. Downloading 6.4 here made the old helper silently produce a
# prefab in a directory the CMake build never reads. Keep this helper narrow and explicit.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File zygisk-native\fetch-prebuilt.ps1
#   powershell -ExecutionPolicy Bypass -File zygisk-native\fetch-prebuilt.ps1 -Proxy http://127.0.0.1:7890

[CmdletBinding()]
param([string]$Proxy)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$dest = Join-Path $root 'third_party\prebuilt'
New-Item -ItemType Directory -Force -Path $dest | Out-Null

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Get-PinnedAar([hashtable]$item) {
    $aar = Join-Path $dest $item.File
    $needDownload = $true
    if (Test-Path -LiteralPath $aar) {
        $actual = (Get-FileHash -LiteralPath $aar -Algorithm SHA256).Hash.ToLowerInvariant()
        $needDownload = ($actual -ne $item.Sha256)
    }
    if ($needDownload) {
        Write-Host "downloading pinned $($item.File)"
        $tmp = "$aar.download"
        $req = @{ Uri = $item.Url; OutFile = $tmp; UseBasicParsing = $true }
        if ($Proxy) { $req['Proxy'] = $Proxy }
        try {
            Invoke-WebRequest @req | Out-Null
            $actual = (Get-FileHash -LiteralPath $tmp -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($actual -ne $item.Sha256) { throw "SHA-256 mismatch for $($item.File): $actual" }
            Move-Item -LiteralPath $tmp -Destination $aar -Force
        } finally {
            if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
        }
    }
    return $aar
}

function Expand-AarPrefix([string]$aar, [string]$prefix, [string]$target, [string]$abiFilter) {
    New-Item -ItemType Directory -Force -Path $target | Out-Null
    $targetFull = [System.IO.Path]::GetFullPath($target) + [System.IO.Path]::DirectorySeparatorChar
    $zip = [System.IO.Compression.ZipFile]::OpenRead($aar)
    try {
        foreach ($entry in $zip.Entries) {
            if (-not $entry.FullName.StartsWith($prefix)) { continue }
            $rel = $entry.FullName.Substring($prefix.Length)
            if (-not $rel -or $rel.EndsWith('/')) { continue }
            if ($abiFilter -and $rel -like 'libs/*' -and $rel -notlike "*$abiFilter*") { continue }
            $outFile = [System.IO.Path]::GetFullPath((Join-Path $target ($rel -replace '/', '\')))
            if (-not $outFile.StartsWith($targetFull, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "unsafe path in AAR: $($entry.FullName)"
            }
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outFile) | Out-Null
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $outFile, $true)
        }
    } finally { $zip.Dispose() }
}

$dobby = @{
    Url = 'https://repo1.maven.org/maven2/io/github/vvb2060/ndk/dobby/1.2/dobby-1.2.aar'
    File = 'dobby-1.2.aar'
    Sha256 = '251f48ae21686d7f69276c50644ca345f450e45110057437f7d76bb14cddf3a1'
}
$dobbyAar = Get-PinnedAar $dobby
Expand-AarPrefix $dobbyAar 'prefab/modules/dobby/' (Join-Path $dest 'dobby_prefab') 'android.arm64-v8a'

# LSPlant's C++23 std modules need the libcxx n30 prefab; build_lsplant.ps1 expects it here.
$libcxx = @{
    Url = 'https://repo1.maven.org/maven2/org/lsposed/libcxx/libcxx/30.0.16248370/libcxx-30.0.16248370.aar'
    File = 'libcxx-30.0.16248370.aar'
    Sha256 = '8bb6839964cdd5b814255c2674a9bb4a7ba5a6b2e15284c307694a571e8d5f7c'
}
$libcxxAar = Get-PinnedAar $libcxx
Expand-AarPrefix $libcxxAar 'prefab/' (Join-Path $dest 'libcxx_n30_prefab\prefab') ''
$cxxConfig = Join-Path $dest 'libcxx_n30_prefab\prefab\modules\cxx\include\prefab\cmake-config.cmake'
if (-not (Test-Path -LiteralPath $cxxConfig)) { throw "libcxx n30 prefab incomplete: $cxxConfig" }

$lsplant = Join-Path $dest 'lsplant_master_prefab\libs\android.arm64-v8a\liblsplant.so'
if (-not (Test-Path -LiteralPath $lsplant)) {
    throw "LSPlant master prefab missing: $lsplant. Build it with tools\build_lsplant.ps1 from the pinned master snapshot; do not substitute Maven 6.4."
}
Write-Host "prebuilt dependencies ready: Dobby 1.2, libcxx n30 (SHA-256 verified), LSPlant master present"
