<#
Sends the notes address and the phone token to the Notes app over USB, so the long token never
has to be typed on the phone. The phone needs USB debugging on (or the emulator).

    powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws -Token <phone token>

For the local test server from the emulator:  -Url http://10.0.2.2:8790  (debug build only)
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$Token,
    [string]$Serial = ''
)
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $adb)) { $adb = 'adb' }
$target = @(); if ($Serial) { $target = @('-s', $Serial) }
# The token is passed to adb directly, not through a shell string, so special characters are safe.
$out = & $adb @target shell am broadcast -a com.rajadi.lockdown.notes.action.CONFIGURE -n com.rajadi.lockdown.notes/.ConfigReceiver --es url $Url --es token $Token 2>&1
$line = ($out | Select-String -Pattern 'data="' | Select-Object -First 1)
if ($line -and $line.Line -match 'data="saved"') { Write-Host 'Saved on the phone. Notes not yet synced are being sent.' -ForegroundColor Green; exit 0 }
Write-Host ('Not saved: ' + ($out -join ' ')) -ForegroundColor Red
exit 1
