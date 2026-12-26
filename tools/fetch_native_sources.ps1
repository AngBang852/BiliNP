# Fetch the pinned native sources used by BiliNP.
#
#   powershell -ExecutionPolicy Bypass -File tools\fetch_native_sources.ps1
#
# Existing git checkouts must be at the pinned commit; existing non-git snapshots are
# left untouched (and must be audited separately). LSPlant's three local Android 16
# overlay files are copied after checkout. Run zygisk-native\fetch-prebuilt.ps1 next.
[CmdletBinding()]
param([string]$Root)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if (-not $Root) { $Root = $projectRoot }
$third = Join-Path $Root 'third_party'
New-Item -ItemType Directory -Force -Path $third | Out-Null

function Ensure-Repo([string]$name, [string]$url, [string]$commit, [string]$dest) {
    if (Test-Path -LiteralPath $dest) {
        if (Test-Path -LiteralPath (Join-Path $dest '.git')) {
            $head = (& git -C $dest rev-parse HEAD).Trim()
            if ($LASTEXITCODE -ne 0 -or $head -ne $commit) {
                throw "$name checkout mismatch: expected $commit, got $head ($dest)"
            }
            Write-Host "$name already at $commit"
        } else {
            Write-Host "$name existing non-git snapshot kept: $dest"
        }
        return
    }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
    Write-Host "cloning $name @ $commit"
    & git clone --quiet --no-checkout $url $dest
    if ($LASTEXITCODE -ne 0) { throw "git clone failed for $name" }
    & git -C $dest fetch --quiet --depth 1 origin $commit
    if ($LASTEXITCODE -ne 0) { throw "git fetch failed for $name @ $commit" }
    & git -C $dest checkout --quiet --detach $commit
    if ($LASTEXITCODE -ne 0) { throw "git checkout failed for $name @ $commit" }
}

Ensure-Repo 'LSPlant' 'https://github.com/LSPosed/LSPlant.git' `
    '40cb19489f4bc2fae19907d7f924d6f58869e0a1' (Join-Path $third 'lsplant-master\lsplant')
Ensure-Repo 'Dobby' 'https://github.com/jmpews/Dobby.git' `
    '5dfc8546954ce3b3198132ab13fddb89ee92cdd7' (Join-Path $third 'dobby')
Ensure-Repo 'xz-embedded' 'https://github.com/tukaani-project/xz-embedded.git' `
    'ae63ae3a36ed01724674e8f3d750dc47bf125410' (Join-Path $third 'xz-embedded')

$overlay = Join-Path $projectRoot 'patches\lsplant-master'
$jni = Join-Path $third 'lsplant-master\lsplant\src\main\jni'
foreach ($rel in @('lsplant.cc', 'art\runtime\class_linker.cxx', 'art\runtime\instrumentation.cxx')) {
    $src = Join-Path $overlay $rel
    $dst = Join-Path $jni $rel
    if (-not (Test-Path -LiteralPath $src)) { throw "missing LSPlant overlay: $src" }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dst) | Out-Null
    Copy-Item -LiteralPath $src -Destination $dst -Force
}
Write-Host 'native source snapshots ready; LSPlant overlays applied'
