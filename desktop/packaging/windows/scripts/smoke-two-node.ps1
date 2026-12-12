# smoke-two-node.ps1: two real node processes on this Windows machine, on the PACKAGED runtime (S3 stage C). VIRTUALIZED when run on a hosted runner, NOT DEVICE EVIDENCE.
#   smoke-two-node.ps1 -Image <dir of asom-node.exe> [-Evidence <file.jsonl>]
# Needs `.\gradlew.bat -p desktop :packaging:windows:winplatform:testkitInstall` first (the test-only node: WinTestLauncher; never a package).
param(
  [Parameter(Mandatory = $true)][string]$Image,
  [string]$Evidence = ""
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path (Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) "..\..\..\..")).Path
$lib = Join-Path $repo "desktop\packaging\windows\winplatform\build\testkit\lib"
if (-not (Test-Path $lib)) { Write-Error "smoke-two-node: $lib is missing: run :packaging:windows:winplatform:testkitInstall"; exit 2 }
$args2 = @((Join-Path $repo "desktop\packaging\ci\mesh_two_process.py"), "--lib", $lib, "--main", "xyz.mdhv.asom.desktop.testkit.WinTestLauncher", "--java", (Join-Path $Image "runtime\bin\java.exe"))
if ($Evidence) { $args2 += @("--evidence", $Evidence) }
& python @args2
exit $LASTEXITCODE
