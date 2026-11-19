<#
Sends the inbox address and the phone token to the Notifications app over USB, so the long
token never has to be typed on the phone, then keeps the app out of Android's deep sleep (Doze)
so right-away messages arrive on time. The phone needs USB debugging on (or the emulator).

    powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws

It asks for the phone token and hides it while you paste it, so the token stays out of
PowerShell's history. -Token <phone token> still works, for example from another script.

For the local test server from the emulator:  -Url http://10.0.2.2:8787  (debug build only)
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [string]$Token = '',
    [string]$Serial = ''
)
$package = 'com.rajadi.lockdown.notify'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $adb)) { $adb = 'adb' }
$target = @(); if ($Serial) { $target = @('-s', $Serial) }

if (-not $Token) {
    $secure = Read-Host -Prompt 'Phone token' -AsSecureString
    # Plain text only for the moment it is handed to adb.
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { $Token = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}
$Url = $Url.Trim(); $Token = $Token.Trim()
if (-not $Token) { Write-Host 'Not saved: no token given.' -ForegroundColor Red; exit 1 }
# Windows PowerShell cannot hand a double quote to adb intact, and neither value ever has one or a space.
if ($Url -match '[\s"]' -or $Token -match '[\s"]') { Write-Host 'Not saved: the address and token cannot contain spaces or quotes.' -ForegroundColor Red; exit 1 }

# adb shell joins its arguments into one command line, which the phone's shell then reads again.
# So each value goes in single quotes for that shell (a single quote inside becomes '\'').
function Format-ForPhone([string]$value) { "'" + $value.Replace("'", "'\''") + "'" }

$out = & $adb @target shell am broadcast -a "$package.action.CONFIGURE" -n "$package/.ConfigReceiver" --es url (Format-ForPhone $Url) --es token (Format-ForPhone $Token) 2>&1
$Token = $null
$line = ($out | Select-String -Pattern 'data="' | Select-Object -First 1)
$saved = [bool]($line -and $line.Line -match 'data="saved"')
if ($saved) { Write-Host 'Saved on the phone. Waiting messages are being sent.' -ForegroundColor Green }
else { Write-Host ('Not saved: ' + ($out -join ' ')) -ForegroundColor Red }

# In deep sleep Android runs background work only in short windows hours apart, and the 15-minute
# check is the only way messages arrive. The app cannot exempt itself on a locked phone, so adb does
# it: on the battery allowlist the check keeps running. (Already on it also reports "Added".)
$idle = & $adb @target shell dumpsys deviceidle whitelist "+$package" 2>&1
$exempt = ($idle -join ' ') -match ('Added: ' + [regex]::Escape($package))
if ($exempt) { Write-Host 'Kept out of deep sleep: right-away messages arrive on time.' -ForegroundColor Green }
else { Write-Host ('Not kept out of deep sleep: ' + ($idle -join ' ')) -ForegroundColor Red }

if ($saved -and $exempt) { exit 0 }
exit 1
