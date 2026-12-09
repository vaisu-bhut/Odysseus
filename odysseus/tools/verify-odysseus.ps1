<#
Checks that Odysseus's lock is really in force on the connected phone or emulator.
Read-only: it opens a few screens and web links, and changes nothing.

Run from PowerShell with the phone connected over USB (USB debugging on, debug build of Odysseus):
    powershell -ExecutionPolicy Bypass -File tools\verify-odysseus.ps1
Pick a device when more than one is connected:
    powershell -ExecutionPolicy Bypass -File tools\verify-odysseus.ps1 -Serial emulator-5554

Exit code = number of failed checks.
#>
param(
    [string]$Serial = ''
)

$ErrorActionPreference = 'Continue'
$Odysseus = 'com.odysseus'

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
function PatternMatches([string]$pattern, [string]$pkg) {
    if ($pattern.EndsWith('.*')) { $f = $pattern.Substring(0, $pattern.Length - 2); return ($pkg -eq $f -or $pkg.StartsWith("$f.")) }
    return $pkg -eq $pattern
}

# ------------------------------------------------------------------ device
$model = (Sh 'getprop ro.product.model').Trim()
$release = (Sh 'getprop ro.build.version.release').Trim()
$sdk = [int]((Sh 'getprop ro.build.version.sdk').Trim())
if (-not $model) { Write-Host 'No device found. Connect a phone or start the emulator.' -ForegroundColor Red; exit 99 }
Info "Device: $model, Android $release (API $sdk)"

# ------------------------------------------------------------------ Odysseus's own report
$prefs = Sh "run-as $Odysseus cat shared_prefs/odysseus_state.xml"
$report = $null
if ($prefs -match '<string name="report">([^<]*)</string>') {
    $json = [System.Net.WebUtility]::HtmlDecode($Matches[1])
    $report = $json | ConvertFrom-Json
}
Check 'Odysseus has applied the policy (report found)' ($null -ne $report) $(if (-not $report) { 'Needs the debug build of Odysseus and a finished "Lock this phone".' })
if (-not $report) { Write-Host "`n$($script:passed) passed, $($script:failed) failed"; exit $script:failed }

$fails = @($report.lines | Where-Object { $_.status -eq 'FAIL' })
Check 'Report has no FAIL lines' ($fails.Count -eq 0) (($fails | ForEach-Object { "$($_.area): $($_.item) $($_.detail)" }) -join '; ')
$report.lines | Where-Object { $_.status -eq 'WARN' } | ForEach-Object { Info ("Report warning: $($_.area): $($_.item)  $($_.detail)") }
function ReportLine([string]$area, [string]$item) { @($report.lines | Where-Object { $_.area -eq $area -and $_.item -eq $item }) | Select-Object -First 1 }

# This folder's policy.json: the blocklist, Samsung's apps, breaks and restrictions follow it.
$policyFile = Join-Path $PSScriptRoot '..\app\src\main\assets\policy.json'
$policyJson = if (Test-Path $policyFile) { Get-Content -Raw -Path $policyFile | ConvertFrom-Json } else { $null }
Check 'policy.json found' ($null -ne $policyJson) $policyFile
$browser = if ($policyJson -and $policyJson.blocked) { $policyJson.blocked.onlyBrowser } else { $null }
$debugMode = $null -ne (ReportLine 'Restrictions' 'Debug mode')

# ------------------------------------------------------------------ Odysseus in charge
$dp = Sh 'dumpsys device_policy'
Check 'Odysseus is the device owner (it cannot be uninstalled)' ($dp -match "Device Owner:[\s\S]{0,200}package=$([regex]::Escape($Odysseus))")
Check 'Odysseus cannot be force-stopped or cleared' ($dp -match ('(?s)userControlDisabledPackages(?:(?!PolicyKey).){0,3000}' + [regex]::Escape($Odysseus)))

Adb shell input keyevent KEYCODE_HOME | Out-Null
Start-Sleep -Seconds 2
$acts = Sh 'dumpsys activity activities'
Check 'Home button lands on Odysseus' ($acts -match "topResumedActivity=.*$([regex]::Escape($Odysseus))/")
Check 'No kiosk mode (apps open normally)' ($acts -notmatch 'mLockTaskModeState=LOCKED')

# ------------------------------------------------------------------ apps
$visible = @(Adb shell cmd package query-activities -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --components |
    ForEach-Object { ($_ -split '/')[0].Trim() } | Where-Object { $_ } | Sort-Object -Unique)
Info "$($visible.Count) apps with icons"

# Blocked apps: none may have an icon or open (system ones are hidden, others uninstalled).
$blockedPatterns = @($policyJson.blocked.packages)
$blockedVisible = @($visible | Where-Object { $p = $_; @($blockedPatterns | Where-Object { PatternMatches $_ $p }).Count -gt 0 })
Check 'No blocked app has an icon' ($blockedVisible.Count -eq 0) ($blockedVisible -join ', ')
$blockedNow = @()
foreach ($p in @($blockedPatterns | Where-Object { $_ -notmatch '\*' })) {
    if ((Sh "pm list packages -u $p") -match ("(?m)^package:" + [regex]::Escape($p) + "\s*$")) { $blockedNow += $p }
}
$openable = @($blockedNow | Where-Object { -not ((Sh "monkey -p $_ -c android.intent.category.LAUNCHER 1") -match 'No activities found') })
Check 'No blocked app can open' ($openable.Count -eq 0) ($(if ($openable.Count) { 'Can open: ' + ($openable -join ', ') } else { "$($blockedNow.Count) blocked apps on the phone, all hidden" }))

# Samsung's own apps: only the ones Odysseus keeps have icons.
$families = @($policyJson.samsungApps.families)
$keptLine = ReportLine 'Packages' 'Samsung apps kept'
$kept = @(if ($keptLine) { $keptLine.detail -split ',\s*' } else { @() })
$samsungVisible = @($visible | Where-Object { $p = $_; @($families | Where-Object { PatternMatches $_ $p }).Count -gt 0 })
$strayed = @($samsungVisible | Where-Object { $_ -notin $kept })
Check "Only kept Samsung apps have icons" ($strayed.Count -eq 0) ($(if ($strayed.Count) { 'Unexpected: ' + ($strayed -join ', ') } else { "$($samsungVisible.Count) Samsung apps with icons, all kept on purpose" }))
foreach ($p in 'com.sec.android.app.sbrowser', 'com.sec.android.app.samsungapps', 'com.samsung.android.app.notes', 'com.samsung.android.spay') {
    # -u: hidden apps count as on the phone (pm path skips them).
    if (-not ((Sh "pm list packages -u $p") -match ("(?m)^package:" + [regex]::Escape($p) + "\s*$"))) { continue }
    Check "Samsung app cannot open: $p" ((Sh "monkey -p $p -c android.intent.category.LAUNCHER 1") -match 'No activities found')
}

# Nothing else is hidden or locked: Google's apps keep their icons, any app can be uninstalled.
foreach ($p in 'com.android.vending', 'com.google.android.gm', 'com.google.android.apps.maps', 'com.android.settings') {
    if (-not ((Sh "pm list packages -u $p") -match ("(?m)^package:" + [regex]::Escape($p) + "\s*$"))) { continue }
    Check "Still has its icon: $p" ($p -in $visible)
}
Check 'No app is protected from uninstalling' (-not ($dp -match '(?s)packageUninstallBlocked(?:(?!PolicyKey).){0,600}mValue= true'))

# ------------------------------------------------------------------ Settings and the web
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
Check 'Android Settings opens' ($r.Top -eq 'com.android.settings') "top app: $($r.Top)"
$r = TopAfter 'am start -a android.settings.WIFI_SETTINGS'
Check 'Wi-Fi settings open' ($r.Top -eq 'com.android.settings') "top app: $($r.Top)"
$r = TopAfter 'am start -a android.intent.action.VIEW -d https://www.youtube.com'
$browserInstalled = $browser -and ((Sh "pm path $browser") -match 'package:')
if ($browserInstalled) {
    Check "Web links open only in $browser (it shows YouTube as blocked)" ($r.Top -eq $Odysseus -or $r.Top -eq $browser) "top app: $($r.Top)"
} else {
    Check 'Web links have no browser to open in' ($r.Top -eq $Odysseus) "top app: $($r.Top)"
}
Adb shell input keyevent KEYCODE_HOME | Out-Null

# ------------------------------------------------------------------ firewall (breaks only)
$vpnApp = (Sh 'settings get secure always_on_vpn_app').Trim()
$vpnLock = (Sh 'settings get secure always_on_vpn_lockdown').Trim()
Check 'Breaks firewall is the always-on VPN' ($vpnApp -eq $Odysseus) "always_on_vpn_app=$vpnApp"
Check 'Block connections without VPN is off (other apps go around it)' ($vpnLock -ne '1') "always_on_vpn_lockdown=$vpnLock"
# The tunnel holds Odysseus, plus the app on a break (or every app with breaks while usage access is off).
$conn = Sh 'dumpsys connectivity'
$uid = if ((Sh "pm list packages -U $Odysseus") -match "package:$([regex]::Escape($Odysseus)) uid:(\d+)") { $Matches[1] } else { '' }
$ranges = if ($conn -match '(?i)VPN[^\n]*Uids: <\{([^}]*)\}>') { $Matches[1] } else { '' }
# App ids only (10000-19999); each app's SDK sandbox (20000 and up) comes along with it.
$apps = @($ranges -split ',\s*' | Where-Object { $_ } | ForEach-Object { [int](($_ -split '-')[0]) % 100000 } |
    Where-Object { $_ -lt 20000 } | Sort-Object -Unique)
Check 'The tunnel is up and holds Odysseus' ($uid -and ([int]$uid -in $apps)) "uids in tunnel: $($apps -join ', ')"
Check 'At most the app on a break is inside with it' ($apps.Count -le 2) "uids in tunnel: $($apps -join ', ')"

# ------------------------------------------------------------------ restrictions
# Only the "Effective restrictions" of the main user count.
$effective = @()
$inBlock = $false
foreach ($line in (Adb shell dumpsys user)) {
    if ($line -match '^(\s*)Effective restrictions:') { $inBlock = $true; $indent = $Matches[1].Length; continue }
    if ($inBlock) {
        if ($line -match '^(\s*)(\S+)\s*$' -and $Matches[1].Length -gt $indent) { $effective += $Matches[2] }
        else { break }
    }
}
Info ("Active restrictions: " + ($effective -join ', '))
$newerThan = @{ 'no_add_clone_profile' = 34; 'no_add_private_profile' = 35 }
$must = @($policyJson.restrictions)
if (-not $debugMode) { $must += @($policyJson.restrictionsOutsideDebug) }
foreach ($k in ($must | Where-Object { $_ } | Select-Object -Unique)) {
    if ($newerThan.ContainsKey($k) -and $sdk -lt $newerThan[$k]) { continue }
    Check "Restriction on: $k" ($effective -contains $k)
}
# What stays yours: uninstalling and switching off apps, installs from Play Store, accounts, default
# apps, Wi-Fi, Bluetooth and USB file transfer.
foreach ($k in 'no_control_apps', 'no_uninstall_apps', 'no_install_apps', 'no_modify_accounts', 'disallow_config_default_apps',
    'no_config_wifi', 'no_change_wifi_state', 'no_config_bluetooth', 'no_bluetooth', 'no_usb_file_transfer', 'no_physical_media') {
    Check "Left to you (not restricted): $k" (-not ($effective -contains $k))
}

# ------------------------------------------------------------------ browser, breaks, permissions
$browserLine = @($report.lines | Where-Object { $_.area -eq 'Browser' }) | Select-Object -First 1
if ($browserInstalled) { Check "$browser has the blocked sites" ($browserLine.status -eq 'OK') $browserLine.detail }
else { Info "$browser is not installed yet; install it from Play Store." }

$usageOp = Sh "appops get $Odysseus GET_USAGE_STATS"
Check 'Odysseus has usage access (internet breaks)' ($usageOp -match 'allow') "$usageOp  Fix: adb shell appops set $Odysseus GET_USAGE_STATS allow"
$breakLine = ReportLine 'Breaks' 'Internet breaks'
if ($breakLine) { Check 'Internet breaks are running' ($breakLine.status -eq 'OK') $breakLine.detail }
$appsLine = ReportLine 'Breaks' 'Apps with breaks'
if ($appsLine) {
    $breakApps = @(($appsLine.detail -replace '^\d+:\s*', '') -split ',\s*' | Where-Object { $_ -and $_ -ne 'None' })
    $exemptHit = @($breakApps | Where-Object { $_ -in @($policyJson.breaks.exempt) -or $_ -eq $Odysseus })
    Check 'No exempt app gets breaks' ($exemptHit.Count -eq 0) ($exemptHit -join ', ')
    Info "Apps with breaks: $($breakApps -join ', ')"
}
$permLine = ReportLine 'Permissions' 'Apps ask the normal way'
Check 'Apps ask for permissions the normal way' ($null -ne $permLine)

$animLine = @($report.lines | Where-Object { $_.area -eq 'Animations' }) | Select-Object -First 1
if ($animLine -and $animLine.item -ne 'Left as the phone has them') {
    $scales = foreach ($k in 'window_animation_scale', 'transition_animation_scale', 'animator_duration_scale') { (Sh "settings get global $k").Trim() }
    Check 'Animations off everywhere (all three speeds 0)' (@($scales | Where-Object { $_ -notin '0', '0.0' }).Count -eq 0) ("scales: " + ($scales -join ', '))
}

# ------------------------------------------------------------------ summary
Write-Host ''
Write-Host ("{0} passed, {1} failed" -f $script:passed, $script:failed) -ForegroundColor $(if ($script:failed) { 'Red' } else { 'Green' })
exit $script:failed
