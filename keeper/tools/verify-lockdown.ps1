<#
Checks that Keeper's lockdown is really in force on the connected phone or emulator.
Read-only: it opens a few screens to prove they are blocked, and changes nothing.

Run from PowerShell with the phone connected over USB (USB debugging on, debug build of Keeper):
    powershell -ExecutionPolicy Bypass -File tools\verify-lockdown.ps1
Pick a device when more than one is connected:
    powershell -ExecutionPolicy Bypass -File tools\verify-lockdown.ps1 -Serial emulator-5554

Exit code = number of failed checks.
#>
param(
    [string]$Serial = ''
)

$ErrorActionPreference = 'Continue'
$Keeper = 'com.rajadi.lockdown'

$adbPath = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $adbPath)) { $adbPath = 'adb' }

function Adb {
    $all = @()
    if ($Serial) { $all += @('-s', $Serial) }
    $all += $args
    & $adbPath @all 2>$null
}
function Sh([string]$cmd) { (Adb shell $cmd) -join "`n" }

$script:failed = 0
$script:passed = 0
function Check([string]$name, [bool]$ok, [string]$detail = '') {
    if ($ok) { $script:passed++; Write-Host ("PASS  " + $name) -ForegroundColor Green }
    else { $script:failed++; Write-Host ("FAIL  " + $name) -ForegroundColor Red }
    if ($detail) { Write-Host ("      " + $detail) -ForegroundColor DarkGray }
}
function Info([string]$text) { Write-Host ("INFO  " + $text) -ForegroundColor DarkCyan }

# ------------------------------------------------------------------ device
$model = (Sh 'getprop ro.product.model').Trim()
$release = (Sh 'getprop ro.build.version.release').Trim()
$sdk = [int]((Sh 'getprop ro.build.version.sdk').Trim())
if (-not $model) { Write-Host 'No device found. Connect a phone or start the emulator.' -ForegroundColor Red; exit 99 }
Info "Device: $model, Android $release (API $sdk)"

# ------------------------------------------------------------------ Keeper's own report
$prefs = Sh "run-as $Keeper cat shared_prefs/keeper_state.xml"
$report = $null
if ($prefs -match '<string name="report">([^<]*)</string>') {
    $json = [System.Net.WebUtility]::HtmlDecode($Matches[1])
    $report = $json | ConvertFrom-Json
}
Check 'Keeper has applied the policy (report found)' ($null -ne $report) $(if (-not $report) { 'Needs the debug build of Keeper and a finished "Lock this phone".' })
if (-not $report) { Write-Host "`n$($script:passed) passed, $($script:failed) failed"; exit $script:failed }

$fails = @($report.lines | Where-Object { $_.status -eq 'FAIL' })
Check 'Report has no FAIL lines' ($fails.Count -eq 0) (($fails | ForEach-Object { "$($_.area): $($_.item) $($_.detail)" }) -join '; ')
$report.lines | Where-Object { $_.status -eq 'WARN' } | ForEach-Object { Info ("Report warning: $($_.area): $($_.item)  $($_.detail)") }

# Allowed packages, as Keeper resolved them on this phone.
$allowed = @{}
$internet = @()
foreach ($l in $report.lines | Where-Object { $_.area -eq 'Apps' -and $_.status -eq 'OK' }) {
    $pkg = ($l.detail -split ' ')[0].Trim()
    $allowed[$l.item] = $pkg
    if ($l.detail -match '\(internet\)') { $internet += $pkg }
}
Info ("Allowed apps: " + (($allowed.GetEnumerator() | Sort-Object Name | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join ', '))

# ------------------------------------------------------------------ device owner and kiosk
$dp = Sh 'dumpsys device_policy'
Check 'Keeper is the device owner' ($dp -match "Device Owner:[\s\S]{0,200}package=$([regex]::Escape($Keeper))")

Adb shell input keyevent KEYCODE_HOME | Out-Null
Start-Sleep -Seconds 2
$acts = Sh 'dumpsys activity activities'
Check 'Kiosk mode (lock task) is LOCKED' ($acts -match 'mLockTaskModeState=LOCKED')
Check 'Home button lands on Keeper' ($acts -match "topResumedActivity=.*$([regex]::Escape($Keeper))/")

# ------------------------------------------------------------------ visible apps
$visible = @(Adb shell cmd package query-activities -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --components |
    ForEach-Object { ($_ -split '/')[0].Trim() } | Where-Object { $_ } | Sort-Object -Unique)
# Android's Settings keeps its icon (it is needed while booting) but kiosk mode blocks it; checked below.
$expected = @($allowed.Values) + @($Keeper, 'com.android.settings')
$extra = @($visible | Where-Object { $_ -notin $expected })
Check 'Only allowed apps have icons' ($extra.Count -eq 0) ($(if ($extra.Count) { 'Unexpected: ' + ($extra -join ', ') } else { "$($visible.Count) apps with icons" }))

foreach ($p in 'com.android.vending', 'com.android.chrome', 'com.google.android.youtube', 'com.google.android.gm',
    'com.google.android.googlequicksearchbox', 'com.sec.android.app.sbrowser', 'com.sec.android.app.samsungapps', 'com.sec.android.gallery3d') {
    $installed = (Sh "pm path $p") -match 'package:'
    if (-not $installed) { continue }
    $out = Sh "monkey -p $p -c android.intent.category.LAUNCHER 1"
    Check "Hidden app cannot open: $p" ($out -match 'No activities found')
}

# ------------------------------------------------------------------ ways out
function TopAfter([string]$cmd) {
    Adb shell input keyevent KEYCODE_HOME | Out-Null
    Start-Sleep -Milliseconds 800
    $o = Sh $cmd
    Start-Sleep -Seconds 2
    $t = Sh 'dumpsys activity activities'
    $top = if ($t -match 'topResumedActivity=ActivityRecord\{\S+ \S+ ([^/ ]+)/') { $Matches[1] } else { '?' }
    [pscustomobject]@{ Output = $o; Top = $top }
}
$r = TopAfter 'am start -a android.settings.SETTINGS'
Check 'Android Settings cannot open' ($r.Top -ne 'com.android.settings') "top app: $($r.Top)"
$r = TopAfter 'am start -a android.settings.WIFI_SETTINGS'
Check 'Wi-Fi settings cannot open' ($r.Top -ne 'com.android.settings') "top app: $($r.Top)"
$r = TopAfter 'am start -a android.intent.action.VIEW -d https://www.youtube.com'
Check 'Web links have nothing to open' ($r.Top -eq $Keeper) "top app: $($r.Top)"
foreach ($a in 'android.intent.action.ASSIST', 'android.intent.action.VOICE_COMMAND', 'android.intent.action.WEB_SEARCH', 'android.intent.action.VOICE_ASSIST') {
    $r = TopAfter "am start -a $a"
    Check "Assistant intent goes nowhere: $a" ($r.Top -eq $Keeper) "top app: $($r.Top)"
}
Adb shell input keyevent KEYCODE_HOME | Out-Null

# ------------------------------------------------------------------ firewall
$vpnApp = (Sh 'settings get secure always_on_vpn_app').Trim()
$vpnLock = (Sh 'settings get secure always_on_vpn_lockdown').Trim()
$vpnAllow = (Sh 'settings get secure always_on_vpn_lockdown_whitelist').Trim()
Check 'Firewall is the always-on VPN' ($vpnApp -eq $Keeper) "always_on_vpn_app=$vpnApp"
Check 'Firewall is in lockdown mode' ($vpnLock -eq '1') "always_on_vpn_lockdown=$vpnLock"
$allowList = @(if ($vpnAllow -and $vpnAllow -ne 'null') { $vpnAllow -split ',' } else { @() }) | Where-Object { $_ } | Sort-Object
$wantList = @($internet) | Sort-Object
$mapsPkg = $allowed['Maps']
$extraAllow = @($allowList | Where-Object { $_ -notin $wantList -and $_ -ne $mapsPkg })
$missingAllow = @($wantList | Where-Object { $_ -notin $allowList })
$okAllow = ($extraAllow.Count -eq 0 -and $missingAllow.Count -eq 0)
Check 'Only the internet apps bypass the firewall' $okAllow ("allowlist: [" + ($allowList -join ', ') + "]  expected: [" + ($wantList -join ', ') + "]")
if ($allowList -contains $mapsPkg) { Info 'Maps is online right now (Admin switch). Turn it off when done.' }

# ------------------------------------------------------------------ restrictions
$users = Sh 'dumpsys user'
$must = @('no_install_apps', 'no_uninstall_apps', 'no_add_user', 'no_modify_accounts', 'no_config_vpn',
    'disallow_config_private_dns', 'no_config_tethering', 'no_config_location', 'no_config_date_time',
    'no_assist_content', 'no_content_capture', 'no_create_windows')
foreach ($k in $must) {
    if ($k -eq 'no_install_apps' -and $prefs -match 'name="allow_installs" value="true"') { Info 'Installs are allowed right now (Admin switch).'; continue }
    if ($k -eq 'no_assist_content' -and $sdk -lt 35) { continue }
    Check "Restriction on: $k" ($users -match "\b$k\b")
}

# ------------------------------------------------------------------ radios
$wifiTesting = $prefs -match 'name="allow_wifi" value="true"'
$wifiOn = (Sh 'settings get global wifi_on').Trim()
if ($wifiTesting) { Info "Wi-Fi for testing is on (Admin switch). wifi_on=$wifiOn" }
else { Check 'Wi-Fi is off' ($wifiOn -eq '0') "wifi_on=$wifiOn" }
$bt = Sh 'dumpsys bluetooth_manager'
Check 'Bluetooth is off' ($bt -match 'state:\s*OFF' -or $bt -match 'enabled:\s*false')
# Location must really be on, not just allowed: Maps needs a GPS fix.
$locMode = (Sh 'settings get secure location_mode').Trim()
$locLine = @($report.lines | Where-Object { $_.area -eq 'Radios' -and $_.item -eq 'Location' }) | Select-Object -First 1
if ($locLine -and $locLine.detail -match '^On') { Check 'Location is really on' ($locMode -ne '0') "location_mode=$locMode" }
elseif ($locLine) { Check 'Location is off as the policy asks' ($locMode -eq '0') "location_mode=$locMode" }

# ------------------------------------------------------------------ permissions
function Granted([string]$pkg, [string]$perm) {
    $d = Sh "dumpsys package $pkg"
    if ($d -match ("android\.permission\." + $perm + ": granted=(true|false)")) { return $Matches[1] -eq 'true' }
    return $null
}
if ($allowed['Camera']) {
    $c = $allowed['Camera']
    Check 'Camera can use the camera' ((Granted $c 'CAMERA') -eq $true)
    $mic = Granted $c 'RECORD_AUDIO'; if ($null -ne $mic) { Check 'Camera has no microphone' ($mic -eq $false) }
    $loc = Granted $c 'ACCESS_FINE_LOCATION'; if ($null -ne $loc) { Check 'Camera has no location' ($loc -eq $false) }
}
if ($mapsPkg) { Check 'Maps has location' ((Granted $mapsPkg 'ACCESS_FINE_LOCATION') -eq $true) }
if ($allowed['Messages']) { $loc = Granted $allowed['Messages'] 'ACCESS_FINE_LOCATION'; if ($null -ne $loc) { Check 'Messages has no location' ($loc -eq $false) } }
if ($allowed['Phone']) { Check 'Phone can use the microphone' ((Granted $allowed['Phone'] 'RECORD_AUDIO') -eq $true) }
$autoDeny = @($report.lines | Where-Object { $_.item -eq 'New permission requests' -and $_.detail -eq 'Denied automatically' }).Count -gt 0
Check 'New permission requests are denied automatically' $autoDeny

# ------------------------------------------------------------------ summary
Write-Host ''
Write-Host ("{0} passed, {1} failed" -f $script:passed, $script:failed) -ForegroundColor $(if ($script:failed) { 'Red' } else { 'Green' })
exit $script:failed
