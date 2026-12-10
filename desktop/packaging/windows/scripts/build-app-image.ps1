# build-app-image.ps1: the UNSIGNED Windows app image (S3 stage C, brief H). Runs on Windows only (jlink and jpackage build for their own platform and architecture).
#
#   build-app-image.ps1 [-Version <ver>] [-Out <dir>] [-NoGradle]
#
# jlink (JDK 21, modules from ..\jlink-modules.txt, checked against jdeps first) + `jpackage --type app-image` with two console launchers: asom-node.exe (main class
# xyz.mdhv.asom.desktop.win.WinMainKt: the single-identity mutex, then NodeMain) and asom.exe (the owner CLI). Console launchers on purpose: `asom-node.exe --interactive` reads
# its own real console (D-S3-14), and the node prints its banner on stderr.
# Output (last line): app image: <Out>\asom-node        UNSIGNED, not for release.
param(
  [string]$Version = "",
  [string]$Out = "",
  [switch]$NoGradle
)
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$repo = (Resolve-Path (Join-Path $here "..\..\..\..")).Path
if (-not $Out) { $Out = Join-Path $here "..\build" }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$Out = (Resolve-Path $Out).Path

function Fail([string]$m) { Write-Error "build-app-image: $m"; exit 1 }

if (-not $Version) {
  $line = Select-String -Path (Join-Path $repo "desktop\node-core\src\main\kotlin\xyz\mdhv\asom\desktop\NodeEnv.kt") -Pattern 'const val STRING = "([^"]*)"' | Select-Object -First 1
  if (-not $line) { Fail "could not read NodeVersion.STRING" }
  $Version = $line.Matches[0].Groups[1].Value
}
# jpackage wants a numeric version (1 to 3 integers); the scaffold string is shown in BUILD-INFO and by --version
$appver = if ($Version -match '^(\d+(\.\d+){0,2})') { $Matches[1] } else { "0.0.0" }

if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\jpackage.exe"))) { Fail "set JAVA_HOME to a JDK 21 (jlink and jpackage)" }
$jbin = Join-Path $env:JAVA_HOME "bin"
$jv = (& (Join-Path $jbin "jlink.exe") --version) | Select-Object -First 1
if ($jv -notmatch '^21') { Fail "the shipped runtime is JDK 21, found $jv" }

$lib = Join-Path $repo "desktop\packaging\windows\winplatform\build\app\lib"
if (-not $NoGradle) {
  Push-Location $repo
  try { & .\gradlew.bat -p desktop :packaging:windows:winplatform:appLib --console=plain; if ($LASTEXITCODE -ne 0) { Fail "gradle appLib failed" } } finally { Pop-Location }
}
if (-not (Test-Path (Join-Path $lib "winplatform.jar")) -or -not (Test-Path (Join-Path $lib "node-core.jar"))) { Fail "$lib does not hold the node jars" }

# the drift check is the shared bash script (Git for Windows ships bash, awk, comm and paste); it wants a POSIX JAVA_HOME
$bash = (Get-Command bash -ErrorAction Stop).Source
$env:ASOM_LIB = $lib; $env:ASOM_LIST = (Join-Path $here "..\jlink-modules.txt"); $env:ASOM_CHECK = (Join-Path $repo "desktop\packaging\linux\check-jlink-modules.sh")
& $bash -c 'export JAVA_HOME="$(cygpath -u "$JAVA_HOME")"; bash "$(cygpath -u "$ASOM_CHECK")" --lib "$(cygpath -u "$ASOM_LIB")" --list "$(cygpath -u "$ASOM_LIST")"'
if ($LASTEXITCODE -ne 0) { Fail "jlink-modules.txt drifted from what the jars need" }

# modules = [derived] + [added]
$listText = Get-Content (Join-Path $here "..\jlink-modules.txt")
$sec = ""; $mods = New-Object System.Collections.Generic.List[string]
foreach ($l in $listText) {
  if ($l -match '^\[(\w+)\]') { $sec = $Matches[1]; continue }
  if (($sec -eq "derived" -or $sec -eq "added") -and $l -match '^\s*([A-Za-z0-9_.]+)') { if (-not $l.TrimStart().StartsWith("#")) { $mods.Add($Matches[1]) } }
}
$modules = (($mods | Sort-Object -Unique) -join ",")
if (-not $modules) { Fail "no modules read from jlink-modules.txt" }

$work = Join-Path $Out (".work." + [guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Force -Path $work | Out-Null
try {
  & (Join-Path $jbin "jlink.exe") --add-modules $modules --output (Join-Path $work "runtime") --strip-debug --no-header-files --no-man-pages --compress zip-6
  if ($LASTEXITCODE -ne 0) { Fail "jlink failed" }
  $input = Join-Path $work "input"; New-Item -ItemType Directory -Force -Path $input | Out-Null
  Copy-Item (Join-Path $lib "*.jar") $input
  $cliProps = Join-Path $work "asom-cli.properties"
  @("main-jar=node-core.jar", "main-class=xyz.mdhv.asom.desktop.cli.AsomCliMainKt", "description=asom owner CLI", "win-console=true") | Set-Content -Encoding ascii $cliProps
  & (Join-Path $jbin "jpackage.exe") --type app-image --name asom-node --input $input --main-jar winplatform.jar --main-class xyz.mdhv.asom.desktop.win.WinMainKt `
    --runtime-image (Join-Path $work "runtime") --dest (Join-Path $work "dest") --app-version $appver --vendor "asom (UNSIGNED, not for release)" `
    --description "asom node: sovereign model routing; lends compute only when the owner turns it on" --win-console `
    --add-launcher "asom=$cliProps" `
    --java-options "-Dfile.encoding=UTF-8" --java-options "-XX:-CreateCoredumpOnCrash" --java-options "-XX:ErrorFile=NUL" --java-options "-Xmx384m"
  if ($LASTEXITCODE -ne 0) { Fail "jpackage failed" }
  $img = Join-Path $work "dest\asom-node"
  foreach ($f in @("asom-node.exe", "asom.exe")) { if (-not (Test-Path (Join-Path $img $f))) { Fail "jpackage did not produce $f" } }
  "asom-desktop $Version (windows): UNSIGNED, NOT FOR RELEASE. Built by desktop/packaging/windows/scripts/build-app-image.ps1." | Set-Content -Encoding utf8 (Join-Path $img "NOTICE.txt")
  & python (Join-Path $repo "desktop\packaging\check-no-testkit.py") $img | Select-Object -Last 1
  if ($LASTEXITCODE -ne 0) { Fail "the image failed the package check (test kit or launcher hook)" }
  $banner = & (Join-Path $img "asom-node.exe") --version
  Write-Host "build-app-image: launcher says: $banner"
  $dest = Join-Path $Out "asom-node"
  if (Test-Path $dest) { Remove-Item -Recurse -Force $dest }
  Move-Item $img $dest
} finally {
  if (Test-Path $work) { Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue }
}
Write-Host "app image: $(Join-Path $Out 'asom-node')"
