# Fetch the prebuilt native dependencies used by zygisk-native/CMakeLists.txt.
#
#   LSPlant 6.4 (lsplant-standalone) -> liblsplant.so, dlopen'd by the loader
#   Dobby 1.2                        -> libdobby.a, linked into the loader
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File zygisk-native\fetch-prebuilt.ps1
#   powershell -ExecutionPolicy Bypass -File zygisk-native\fetch-prebuilt.ps1 -Proxy http://127.0.0.1:7890
#
# Output: third_party/prebuilt/{lsplant_standalone_prefab,dobby_prefab}

[CmdletBinding()]
param([string]$Proxy)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$dest = Join-Path $root 'third_party\prebuilt'
New-Item -ItemType Directory -Force -Path $dest | Out-Null

$items = @(
    @{ Url = 'https://repo1.maven.org/maven2/org/lsposed/lsplant/lsplant-standalone/6.4/lsplant-standalone-6.4.aar'; File = 'lsplant-standalone-6.4.aar'; Prefix = 'prefab/modules/lsplant/'; Out = 'lsplant_standalone_prefab\lsplant'; OnlyAbi = 'android.arm64-v8a' },
    @{ Url = 'https://repo1.maven.org/maven2/io/github/vvb2060/ndk/dobby/1.2/dobby-1.2.aar'; File = 'dobby-1.2.aar'; Prefix = 'prefab/modules/dobby/'; Out = 'dobby_prefab'; OnlyAbi = 'android.arm64-v8a' }
)

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

foreach ($item in $items) {
    $aar = Join-Path $dest $item.File
    if (-not (Test-Path $aar)) {
        Write-Host "downloading $($item.File)"
        $args = @{ Uri = $item.Url; OutFile = $aar; UseBasicParsing = $true }
        if ($Proxy) { $args['Proxy'] = $Proxy }
        Invoke-WebRequest @args | Out-Null
    }
    $target = Join-Path $dest $item.Out
    New-Item -ItemType Directory -Force -Path $target | Out-Null
    $zip = [System.IO.Compression.ZipFile]::OpenRead($aar)
    try {
        foreach ($entry in $zip.Entries) {
            if (-not $entry.FullName.StartsWith($item.Prefix)) { continue }
            $rel = $entry.FullName.Substring($item.Prefix.Length)
            if (-not $rel -or $rel.EndsWith('/')) { continue }
            $isAbi = $rel -like 'libs/*'
            if ($isAbi -and $rel -notlike "*$($item.OnlyAbi)*") { continue }
            $outFile = Join-Path $target ($rel -replace '/', '\')
            New-Item -ItemType Directory -Force -Path (Split-Path $outFile) | Out-Null
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $outFile, $true)
        }
    } finally { $zip.Dispose() }
    Write-Host "extracted -> $target"
}

Write-Host 'prebuilt dependencies ready.'