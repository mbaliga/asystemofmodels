# smoke-install.ps1: install the UNSIGNED MSI per user, start the packaged node, check it, uninstall (S3 stage C). VIRTUALIZED, NOT DEVICE EVIDENCE.
#
#   smoke-install.ps1 -Msi <file.msi> [-Evidence <file.jsonl>]
# Steps (each one line and one JSON object): install, version, selftest, start (banner says listeners=none), no-listener (the node process holds no TCP listener while the
# mesh is off), status (`asom.exe status --json` runs), interactive-needs-terminal (`--interactive` with redirected input is REFUSED, exit 78), package-check (the installed tree
# has no test kit, no launcher hook), uninstall (the install directory is gone). Exit 0 only if every step passed.
param(
  [Parameter(Mandatory = $true)][string]$Msi,
  [string]$Evidence = ""
)
$ErrorActionPreference = "Stop"
$script:failed = $false
function Rec([string]$step, [bool]$ok, [string]$detail) {
  if (-not $ok) { $script:failed = $true }
  $tag = if ($ok) { "ok  " } else { "FAIL" }
  Write-Host "$tag $step`: $detail"
  if ($Evidence) {
    $o = [ordered]@{ step = $step; ok = $ok; detail = $detail; os = "Windows"; arch = $env:PROCESSOR_ARCHITECTURE; label = "VIRTUALIZED - NOT DEVICE EVIDENCE" }
    ($o | ConvertTo-Json -Compress) | Add-Content -Encoding utf8 $Evidence
  }
}
$repo = (Resolve-Path (Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) "..\..\..\..")).Path
$log = Join-Path $env:TEMP "asom-msi-install.log"
$p = Start-Process msiexec.exe -ArgumentList @("/i", "`"$((Resolve-Path $Msi).Path)`"", "/qn", "/l*v", "`"$log`"") -Wait -PassThru
Rec "install" ($p.ExitCode -eq 0) "msiexec exit $($p.ExitCode) (log $log)"
$dir = Join-Path $env:LOCALAPPDATA "asom-node"
if (-not (Test-Path (Join-Path $dir "asom-node.exe"))) { Rec "install-dir" $false "asom-node.exe not found under $dir"; exit 1 }
$node = Join-Path $dir "asom-node.exe"; $cli = Join-Path $dir "asom.exe"
$v = (& $node --version 2>&1 | Out-String).Trim()
Rec "version" ($LASTEXITCODE -eq 0 -and $v -match "asom-node") $v
& $node --mode=selftest 2>&1 | Out-Null
Rec "selftest" ($LASTEXITCODE -eq 0) "exit $LASTEXITCODE"

$err = Join-Path $env:TEMP "asom-node.err"; $outf = Join-Path $env:TEMP "asom-node.out"
Remove-Item $err, $outf -ErrorAction SilentlyContinue
$proc = Start-Process $node -ArgumentList "--mode=user" -PassThru -NoNewWindow -RedirectStandardError $err -RedirectStandardOutput $outf
$line = ""
for ($i = 0; $i -lt 120; $i++) {
  Start-Sleep -Milliseconds 500
  if (Test-Path $err) { $line = (Select-String -Path $err -Pattern "listeners=" -ErrorAction SilentlyContinue | Select-Object -Last 1) }
  if ($line -or $proc.HasExited) { break }
}
$text = if ($line) { $line.Line } else { (Get-Content $err -ErrorAction SilentlyContinue | Out-String) }
Rec "start" ($text -match "listeners=none") $text
$listen = @(Get-NetTCPConnection -State Listen -OwningProcess $proc.Id -ErrorAction SilentlyContinue)
Rec "no-listener" ($listen.Count -eq 0) "$($listen.Count) TCP listeners owned by the node while the mesh is off"
& $cli status --json 2>&1 | Out-Null
Rec "status" ($LASTEXITCODE -eq 0) "asom.exe status exit $LASTEXITCODE (the Windows control socket is not bound: it answers from the local snapshot)"
if (-not $proc.HasExited) { Stop-Process -Id $proc.Id -Force }

$empty = Join-Path $env:TEMP "empty.txt"
"" | Set-Content -NoNewline $empty
$ip = Start-Process $node -ArgumentList @("--mode=user", "--interactive") -PassThru -Wait -NoNewWindow -RedirectStandardInput $empty -RedirectStandardError (Join-Path $env:TEMP "interactive.err") -RedirectStandardOutput (Join-Path $env:TEMP "interactive.out")
Rec "interactive-needs-terminal" ($ip.ExitCode -eq 78) "exit $($ip.ExitCode) with redirected input (78 = refused without a real console)"

$chk = & python (Join-Path $repo "desktop\packaging\check-no-testkit.py") $dir 2>&1 | Select-Object -Last 1
Rec "package-check" ($LASTEXITCODE -eq 0) "$chk"

$u = Start-Process msiexec.exe -ArgumentList @("/x", "`"$((Resolve-Path $Msi).Path)`"", "/qn") -Wait -PassThru
Rec "uninstall" ($u.ExitCode -eq 0 -and -not (Test-Path (Join-Path $dir "asom-node.exe"))) "msiexec /x exit $($u.ExitCode), asom-node.exe present afterwards: $(Test-Path (Join-Path $dir 'asom-node.exe'))"
if ($script:failed) { exit 1 }
exit 0
