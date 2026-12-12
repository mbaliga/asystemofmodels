# build-msi.ps1: the UNSIGNED per-user MSI around the app image (S3 stage C). Needs WiX Toolset 3.x (candle.exe and light.exe on PATH): jpackage drives it. x64 and arm64 are
# built on their own runners (the architecture is the JDK's). Not signed, not for release.
#
#   build-msi.ps1 -Image <dir of asom-node.exe> [-Out <dir>] [-Version <ver>]
param(
  [Parameter(Mandatory = $true)][string]$Image,
  [string]$Out = "",
  [string]$Version = "0.0.0-scaffold"
)
$ErrorActionPreference = "Stop"
function Fail([string]$m) { Write-Error "build-msi: $m"; exit 1 }
if (-not (Test-Path (Join-Path $Image "asom-node.exe"))) { Fail "-Image must be the app image made by build-app-image.ps1" }
if (-not (Get-Command candle.exe -ErrorAction SilentlyContinue) -or -not (Get-Command light.exe -ErrorAction SilentlyContinue)) { Fail "WiX 3 (candle.exe, light.exe) is not on PATH: jpackage cannot build an MSI without it" }
if (-not $env:JAVA_HOME) { Fail "set JAVA_HOME to a JDK 21" }
if (-not $Out) { $Out = Split-Path -Parent $Image }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$Out = (Resolve-Path $Out).Path
$appver = if ($Version -match '^(\d+(\.\d+){0,2})') { $Matches[1] } else { "0.0.0" }
$arch = if ($env:PROCESSOR_ARCHITECTURE -eq "ARM64") { "arm64" } else { "x64" }
$work = Join-Path $Out (".msi." + [guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Force -Path $work | Out-Null
try {
  # a fixed upgrade UUID so that a newer UNSIGNED build upgrades an older one in place
  & (Join-Path $env:JAVA_HOME "bin\jpackage.exe") --type msi --app-image $Image --name asom-node --app-version $appver --vendor "asom (UNSIGNED, not for release)" `
    --win-per-user-install --win-upgrade-uuid "6f1c2a52-8d3e-4b7a-9a6e-5d0b1b7c3e11" --dest $work --description "asom node (UNSIGNED, not for release)"
  if ($LASTEXITCODE -ne 0) { Fail "jpackage --type msi failed" }
  $msi = Get-ChildItem $work -Filter *.msi | Select-Object -First 1
  if (-not $msi) { Fail "no MSI was produced" }
  $final = Join-Path $Out ("asom-desktop-$Version-windows-$arch-UNSIGNED-not-for-release.msi")
  if (Test-Path $final) { Remove-Item -Force $final }
  Move-Item $msi.FullName $final
} finally {
  if (Test-Path $work) { Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue }
}
Write-Host "msi: $final"
