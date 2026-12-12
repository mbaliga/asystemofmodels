# build_native.ps1: build the asom_engine native library for THIS Windows host (x64 or arm64).
#
#   engine\tools\build_native.ps1 [-Profile P] [-BuildType Release] [-Jobs N] [-Src DIR] [-SkipFetch] [-CMakeArg ARG[]]
#
# Same contract as build_native.sh: fetch by engine/llama.lock, configure with the mandatory no-network options, build,
# run tools/engine/check_no_network_symbols.py on every DLL, stage
#   <repo>\engine\build\native\windows-<x86_64|aarch64>\   (every .dll + native-manifest.json)
# and run engine/tools/check_native_layout.py (dumpbin /dependents against loadOrder). Last line: STAGE=<dir>.
#
#   windows x64   : MSVC cl through Ninja (VS environment from vswhere), profile dl (BACKEND_DL + ALL_VARIANTS).
#   windows arm64 : clang-cl ONLY (Ninja), profile windows-arm64 (no DL, armv8.2-a+dotprod). ERRATA ERR-ENG-1.
#                   MSVC-on-ARM FATALs without GGML_NATIVE and the ALL_VARIANTS ARM branch FATALs on Windows.
# STATUS: written in a container with no Windows and no PowerShell. UNVERIFIED until a hosted windows run has been seen.
param(
    [string]$Profile = "",
    [string]$BuildType = "Release",
    [int]$Jobs = 0,
    [string]$Src = "",
    [switch]$SkipFetch,
    [string[]]$CMakeArg = @()
)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

function Invoke-Native {
    param([string]$Exe, [string[]]$Arguments)
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe failed with exit code $LASTEXITCODE" }
}

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$repo = (Resolve-Path (Join-Path $here "..\..")).Path

$procArch = $env:PROCESSOR_ARCHITECTURE
switch ($procArch) {
    "AMD64" { $arch = "x86_64"; $vsArch = "x64" }
    "ARM64" { $arch = "aarch64"; $vsArch = "arm64" }
    default { throw "unsupported PROCESSOR_ARCHITECTURE: $procArch" }
}
if ($Profile -eq "") { if ($arch -eq "aarch64") { $Profile = "windows-arm64" } else { $Profile = "dl" } }
if ($Jobs -le 0) { $Jobs = [int]$env:NUMBER_OF_PROCESSORS }

$build = Join-Path $repo "engine\build"
$stage = Join-Path $build "native\windows-$arch"
$llamaSrc = if ($Src -ne "") { $Src } else { Join-Path $build "llama-src" }
$cbuild = Join-Path $build "cmake-windows-$arch"
New-Item -ItemType Directory -Force -Path $build | Out-Null

if ((-not $SkipFetch) -and ($Src -eq "")) {
    if (Test-Path $llamaSrc) { Remove-Item -Recurse -Force $llamaSrc }
    Invoke-Native "python" @("-I", (Join-Path $repo "tools\engine\fetch_llama.py"), "--lock", (Join-Path $repo "engine\llama.lock"), "--dest", $llamaSrc)
}

# Import the Visual Studio developer environment (needed for Ninja + clang-cl, harmless for the VS generator).
function Import-VsEnvironment {
    param([string]$TargetArch)
    $vswhere = Join-Path ${env:ProgramFiles(x86)} "Microsoft Visual Studio\Installer\vswhere.exe"
    if (-not (Test-Path $vswhere)) { throw "vswhere.exe not found; Visual Studio Build Tools are required" }
    $vs = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $vs) { $vs = & $vswhere -latest -products * -property installationPath }
    if (-not $vs) { throw "no Visual Studio installation found" }
    $vcvars = Join-Path $vs "VC\Auxiliary\Build\vcvarsall.bat"
    $hostArch = if ($env:PROCESSOR_ARCHITECTURE -eq "ARM64") { "arm64" } else { "x64" }
    $spec = if ($TargetArch -eq $hostArch) { $TargetArch } else { "${hostArch}_$TargetArch" }
    $lines = cmd /c "`"$vcvars`" $spec >nul && set"
    foreach ($l in $lines) {
        $i = $l.IndexOf("=")
        if ($i -gt 0) { Set-Item -Path ("Env:" + $l.Substring(0, $i)) -Value $l.Substring($i + 1) }
    }
}

$compilerNote = ""
$cmakeArgs = @("-S", (Join-Path $repo "engine\native"), "-B", $cbuild,
    "-DLLAMA_SRC_DIR=$llamaSrc", "-DASOM_PROFILE=$Profile")
if ($Profile -eq "windows-arm64") {
    Import-VsEnvironment $vsArch
    $clang = Get-Command clang-cl -ErrorAction SilentlyContinue
    if (-not $clang) { throw "BLOCKED(clang-cl not found): the windows-arm64 profile needs clang-cl (ERRATA ERR-ENG-1)" }
    $clangVersion = (& clang-cl --version | Select-Object -First 1)
    Write-Host "clang-cl: $($clang.Source)"
    Write-Host "clang-cl version: $clangVersion"
    $compilerNote = "clang-cl at $($clang.Source): $clangVersion"
    $cmakeArgs += @("-G", "Ninja", "-DCMAKE_BUILD_TYPE=$BuildType", "-DCMAKE_C_COMPILER=clang-cl", "-DCMAKE_CXX_COMPILER=clang-cl")
} else {
    # MSVC through Ninja after importing whichever Visual Studio vswhere finds: the windows-2025 image no longer has a
    # "Visual Studio 17 2022" generator instance (CI 2026-12-09), and a named VS generator would pin one VS release.
    Import-VsEnvironment $vsArch
    $cl = Get-Command cl -ErrorAction SilentlyContinue
    if (-not $cl) { throw "cl.exe not found after importing the Visual Studio environment" }
    $compilerNote = "MSVC cl at $($cl.Source)"
    $cmakeArgs += @("-G", "Ninja", "-DCMAKE_BUILD_TYPE=$BuildType", "-DCMAKE_C_COMPILER=cl", "-DCMAKE_CXX_COMPILER=cl")
}
$cmakeArgs += $CMakeArg

Write-Host "== configure (windows-$arch, profile $Profile)"
Invoke-Native "cmake" $cmakeArgs
Write-Host "== build"
Invoke-Native "cmake" @("--build", $cbuild, "--config", $BuildType, "-j", "$Jobs")

Write-Host "== no-network symbol check (dumpbin /imports)"
$dlls = Get-ChildItem -Path (Join-Path $cbuild "out") -Filter "*.dll"
if ($dlls.Count -eq 0) { throw "no DLLs were produced" }
if (-not (Get-Command dumpbin -ErrorAction SilentlyContinue)) { Import-VsEnvironment $vsArch }
$dumps = @()
foreach ($d in $dlls) {
    $out = Join-Path $cbuild ("imports-" + $d.Name + ".txt")
    & dumpbin /nologo /imports $d.FullName | Out-File -Encoding ascii $out
    if ($LASTEXITCODE -ne 0) { throw "dumpbin /imports failed for $($d.Name)" }
    $dumps += $out
}
Invoke-Native "python" (@("-I", (Join-Path $repo "tools\engine\check_no_network_symbols.py"), "--dumpbin-output") + $dumps)

Write-Host "== stage"
$mf = @("-I", (Join-Path $repo "engine\tools\make_manifest.py"), "--build-dir", $cbuild, "--stage-dir", $stage, "--os", "windows", "--arch", $arch)
if ($compilerNote -ne "") { $mf += @("--compiler-note", $compilerNote) }
Invoke-Native "python" $mf

Write-Host "== library resolution and loadOrder"
Invoke-Native "python" @("-I", (Join-Path $repo "engine\tools\check_native_layout.py"), $stage)

Write-Host "STAGE=$stage"
