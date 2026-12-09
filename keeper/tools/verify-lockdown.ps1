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

# Admin's maintenance windows that are open right now (each closes by itself), by the phone's clock.
# Keeper treats a window as closed when the clock is before its opening time too.
$open = @{}
$nowMs = [long]((Sh 'date +%s').Trim()) * 1000
foreach ($m in [regex]::Matches($prefs, '<long name="window_until_(\w+)" value="(\d+)"')) {
    $name = $m.Groups[1].Value
    $openedAt = if ($prefs -match ('<long name="window_opened_' + $name + '" value="(\d+)"')) { [long]$Matches[1] } else { 0 }
    if ([long]$m.Groups[2].Value -gt $nowMs -and $nowMs -ge $openedAt) { $open[$name] = $true; Info "Admin window open right now: $name" }
}

# This folder's policy.json: kiosk mode, Play Store, the browser and the restrictions follow it.
$policyFile = Join-Path $PSScriptRoot '..\app\src\main\assets\policy.json'
$policyJson = if (Test-Path $policyFile) { Get-Content -Raw -Path $policyFile | ConvertFrom-Json } else { $null }
Check 'policy.json found' ($null -ne $policyJson) $policyFile
$playStore = [bool]($policyJson -and $policyJson.userApps -and $policyJson.userApps.playStore)
$kiosk = -not ($policyJson -and $policyJson.lockTask -eq $false)
$browser = if ($policyJson -and $policyJson.blocked) { $policyJson.blocked.onlyBrowser } else { $null }

# Allowed packages, as Keeper resolved them on this phone, and your apps (from Play Store).
$allowed = @{}
$internet = @()
$yours = @()
foreach ($l in $report.lines | Where-Object { $_.area -eq 'Apps' -and $_.status -eq 'OK' }) {
    if ($l.item -eq 'Your apps') {
        if ($l.detail -notmatch '^None yet') { $yours = @($l.detail -split ',\s*' | Where-Object { $_ }) }
        continue
    }
    $pkg = ($l.detail -split ' ')[0].Trim()
    $allowed[$l.item] = $pkg
    if ($l.detail -match '\(internet\)') { $internet += $pkg }
}
Info ("Allowed apps: " + (($allowed.GetEnumerator() | Sort-Object Name | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join ', '))
if ($playStore) { Info ("Your apps: " + $(if ($yours.Count) { $yours -join ', ' } else { 'none yet' })) }

# ------------------------------------------------------------------ device owner and kiosk
$dp = Sh 'dumpsys device_policy'
Check 'Keeper is the device owner' ($dp -match "Device Owner:[\s\S]{0,200}package=$([regex]::Escape($Keeper))")

Adb shell input keyevent KEYCODE_HOME | Out-Null
Start-Sleep -Seconds 2
$acts = Sh 'dumpsys activity activities'
if ($kiosk) { Check 'Kiosk mode (lock task) is LOCKED' ($acts -match 'mLockTaskModeState=LOCKED') }
else { Check 'Kiosk mode is off (policy: apps open normally)' ($acts -notmatch 'mLockTaskModeState=LOCKED') }
Check 'Home button lands on Keeper' ($acts -match "topResumedActivity=.*$([regex]::Escape($Keeper))/")

# ------------------------------------------------------------------ USB debugging
# Android forgets a PC allowed with "Always allow" after 7 days without a connection; Keeper sets
# this to 0 (never) whenever it holds WRITE_SECURE_SETTINGS, so the PC stays allowed.
$keeperDump = Sh "dumpsys package $Keeper"
$adbTime = (Sh 'settings get global adb_allowed_connection_time').Trim()
if ($keeperDump -match 'android\.permission\.WRITE_SECURE_SETTINGS: granted=true') {
    Check 'An allowed PC stays allowed for USB debugging' ($adbTime -eq '0') "adb_allowed_connection_time=$adbTime"
} else {
    Info "Keeper cannot write secure settings, so an allowed PC is forgotten after 7 days (adb_allowed_connection_time=$adbTime)."
}

# ------------------------------------------------------------------ visible apps
$visible = @(Adb shell cmd package query-activities -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --components |
    ForEach-Object { ($_ -split '/')[0].Trim() } | Where-Object { $_ } | Sort-Object -Unique)
# Android's Settings keeps its icon (it is needed while booting) but kiosk mode blocks it; checked below.
$expected = @($allowed.Values) + @($yours) + @($Keeper, 'com.android.settings')
$extra = @($visible | Where-Object { $_ -notin $expected })
Check 'Only allowed apps have icons' ($extra.Count -eq 0) ($(if ($extra.Count) { 'Unexpected: ' + ($extra -join ', ') } else { "$($visible.Count) apps with icons" }))

$mustHide = @('com.android.chrome', 'com.google.android.youtube', 'com.google.android.googlequicksearchbox',
    'com.sec.android.app.sbrowser', 'com.sec.android.app.samsungapps', 'com.sec.android.gallery3d')
if (-not $playStore) { $mustHide += 'com.android.vending', 'com.google.android.gm' }
foreach ($p in $mustHide) {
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
if (-not $kiosk) {
    Info 'Kiosk mode is off, so Android Settings can open; its dangerous pages are locked by restrictions (checked below).'
} elseif ($open['usbDebugging'] -or $open['usbTransfer'] -or $open['joinWifi'] -or $open['pairBluetooth']) {
    Info 'An Admin window that opens Android Settings is open right now; Settings checks skipped.'
} else {
    $r = TopAfter 'am start -a android.settings.SETTINGS'
    Check 'Android Settings cannot open' ($r.Top -ne 'com.android.settings') "top app: $($r.Top)"
    $r = TopAfter 'am start -a android.settings.WIFI_SETTINGS'
    Check 'Wi-Fi settings cannot open' ($r.Top -ne 'com.android.settings') "top app: $($r.Top)"
    $r = TopAfter 'am start -a android.settings.BLUETOOTH_SETTINGS'
    Check 'Bluetooth settings cannot open' ($r.Top -ne 'com.android.settings') "top app: $($r.Top)"
}
$r = TopAfter 'am start -a android.intent.action.VIEW -d https://www.youtube.com'
$browserInstalled = $browser -and ((Sh "pm path $browser") -match 'package:')
if ($browserInstalled) {
    Check "Web links open only in $browser (it shows YouTube as blocked)" ($r.Top -eq $Keeper -or $r.Top -eq $browser) "top app: $($r.Top)"
} else {
    Check 'Web links have nothing to open' ($r.Top -eq $Keeper) "top app: $($r.Top)"
}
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
$systemOnline = @()
$sysLine = @($report.lines | Where-Object { $_.area -eq 'Firewall' -and $_.item -eq 'System parts online' }) | Select-Object -First 1
if ($sysLine) { $systemOnline = @($sysLine.detail -split ',\s*' | Where-Object { $_ }) }
$wantList = @($internet) + @($yours) + @($systemOnline) | Sort-Object -Unique
$mapsPkg = $allowed['Maps']
# Maps, and the Wi-Fi sign-in page, may be through only while their Admin window is open.
$mayAlso = @()
if ($open['mapsOnline']) { $mayAlso += $mapsPkg }
if ($open['joinWifi']) { $mayAlso += 'com.google.android.captiveportallogin', 'com.android.captiveportallogin' }
$extraAllow = @($allowList | Where-Object { $_ -notin $wantList -and $_ -notin $mayAlso })
$missingAllow = @($wantList | Where-Object { $_ -notin $allowList })
$okAllow = ($extraAllow.Count -eq 0 -and $missingAllow.Count -eq 0)
Check 'Only the internet apps (and your apps) bypass the firewall' $okAllow ("allowlist: [" + ($allowList -join ', ') + "]  expected: [" + ($wantList -join ', ') + "]")
if ($mapsPkg -and $internet -contains $mapsPkg) { Info 'Maps is online for map downloads (an offline-first map app).' }
elseif ($allowList -contains $mapsPkg) { Info 'Maps is online right now (Admin window).' }

# ------------------------------------------------------------------ background apps
# The internet apps keep running in the background: they cannot be force-stopped, and the
# Notifications app is on Android's battery allowlist so deep sleep (Doze) cannot hold its checks.
$dpDump = Sh 'dumpsys device_policy'
foreach ($role in 'Notifications', 'Notes') {
    if (-not $allowed[$role]) { continue }
    Check "$role cannot be force-stopped" ($dpDump -match ('(?s)userControlDisabledPackages(?:(?!PolicyKey).){0,3000}' + [regex]::Escape($allowed[$role])))
}
# Uninstalling is open for apps from Play Store, but not for the apps Keeper keeps that did not
# come with the phone. (Android 14 and newer show this in the device policy dump.)
foreach ($role in 'Notifications', 'Notes', 'Maps') {
    $pkg = $allowed[$role]
    if (-not $pkg) { continue }
    if ((Sh "pm list packages -s $pkg") -match ('package:' + [regex]::Escape($pkg) + '(\s|$)')) { continue }
    if ($dpDump -match 'packageUninstallBlocked') {
        Check "$role cannot be uninstalled" ($dpDump -match ('(?s)packageUninstallBlocked; mPackageName= ' + [regex]::Escape($pkg) + '\}(?:(?!PolicyKey).){0,600}mValue= true'))
    } else {
        Info "$role uninstall lock: this Android version does not show it; Keeper's report lists it."
    }
}
if ($allowed['Notifications']) {
    $idle = Sh 'dumpsys deviceidle whitelist'
    Check 'Notifications runs in deep sleep (battery allowlist)' ($idle -match [regex]::Escape($allowed['Notifications'])) 'Run tools\set-inbox.ps1 again, or: adb shell dumpsys deviceidle whitelist +com.rajadi.lockdown.notify'
}

# ------------------------------------------------------------------ restrictions
# Only the "Effective restrictions" of the main user count. (The same names also appear in
# Android's lists of defaults for other kinds of users, which say nothing about this phone.)
$effective = @()
$inBlock = $false
foreach ($line in (Adb shell dumpsys user)) {
    if ($line -match '^(\s*)Effective restrictions:') { $inBlock = $true; $indent = $Matches[1].Length; continue }
    if ($inBlock) {
        if ($line -match '^(\s*)(\S+)\s*$' -and $Matches[1].Length -gt $indent) { $effective += $Matches[2] }
        else { break }
    }
}
Info ("Active restrictions: " + $effective.Count)
function Restricted([string]$k) { $effective -contains $k }

# Every restriction in policy.json (this folder's copy), plus restrictionsOutsideDebug once debug
# mode is off, plus the ones Keeper adds by itself. Names from an Android newer than the device's
# are skipped (the same list Keeper uses for its "Not on this Android version" warnings).
$debugMode = @($report.lines | Where-Object { $_.area -eq 'Restrictions' -and $_.item -eq 'Debug mode' }).Count -gt 0
$newerThan = @{ 'no_add_clone_profile' = 34; 'no_grant_admin' = 34; 'disallow_config_default_apps' = 34; 'no_ultra_wideband_radio' = 34; 'no_cellular_2g' = 34;
    'no_add_private_profile' = 35; 'no_assist_content' = 35; 'no_near_field_communication_radio' = 35; 'no_sim_globally' = 35 }
# With Play Store open only installing from anywhere else is locked.
$installKeys = if ($playStore) { @('no_install_unknown_sources', 'no_install_unknown_sources_globally') }
    else { @('no_install_apps', 'no_install_unknown_sources', 'no_install_unknown_sources_globally') }
if ($playStore -and -not $open['installs']) { Check 'Play Store can install (no_install_apps off)' (-not (Restricted 'no_install_apps')) }
if ($playStore) { Check 'Google sign-in allowed (no_modify_accounts off)' (-not (Restricted 'no_modify_accounts')) }
$must = $installKeys + @('no_config_location', 'no_wifi_tethering')
if ($policyJson) {
    $must += @($policyJson.restrictions)
    if (-not $debugMode) { $must += @($policyJson.restrictionsOutsideDebug) }
}
foreach ($k in ($must | Where-Object { $_ } | Select-Object -Unique)) {
    if ($newerThan.ContainsKey($k) -and $sdk -lt $newerThan[$k]) { continue }
    if ($k -in $installKeys -and $open['installs']) { Check "Installs open from Admin ($k lifted)" (-not (Restricted $k)); continue }
    if ($k -eq 'no_debugging_features' -and $open['usbDebugging']) { Info 'USB debugging is open from Admin, so no_debugging_features is lifted for now.'; continue }
    Check "Restriction on: $k" (Restricted $k)
}

# ------------------------------------------------------------------ radios
function RadioLine([string]$item) { @($report.lines | Where-Object { $_.area -eq 'Radios' -and $_.item -eq $item }) | Select-Object -First 1 }
$wifiLine = RadioLine 'Wi-Fi'
$wifiOn = (Sh 'settings get global wifi_on').Trim()
if ($wifiLine.detail -match '^On for testing') { Info "Wi-Fi for testing is on (Admin switch). wifi_on=$wifiOn" }
elseif ($wifiLine.detail -match '^Saved networks only') {
    Check 'Wi-Fi is on, for saved networks' ($wifiOn -ne '0') "wifi_on=$wifiOn"
    if ($open['joinWifi']) { Check 'Joining Wi-Fi from Admin: adding networks allowed' (-not (Restricted 'no_add_wifi_config')) }
    else {
        foreach ($k in 'no_config_wifi', 'no_add_wifi_config', 'no_change_wifi_state') { Check "Wi-Fi networks locked: $k" (Restricted $k) }
    }
    Check 'Wi-Fi Direct off' (Restricted 'no_wifi_direct')
}
else { Check 'Wi-Fi is off' ($wifiOn -eq '0') "wifi_on=$wifiOn" }

$btLine = RadioLine 'Bluetooth'
$bt = Sh 'dumpsys bluetooth_manager'
# The adapter's own state is the first "state:" line of the dump (profiles have their own further down).
$btState = if ($bt -cmatch '(?m)^\s*state:\s*(\S+)') { $Matches[1] } else { '?' }
$btOn = $btState -ceq 'ON'
if ($btLine.detail -match '^(Safe devices only|Pairing open)') {
    Check 'Bluetooth is on, for safe devices' $btOn "state=$btState"
    Check 'Bluetooth file sharing off' (Restricted 'no_bluetooth_sharing')
    if ($open['pairBluetooth']) { Check 'Pairing open from Admin: Bluetooth settings allowed' (-not (Restricted 'no_config_bluetooth')) }
    else {
        Check 'Bluetooth pairing locked' (Restricted 'no_config_bluetooth')
        # Every paired device must be on Keeper's safe list (addresses may be partly hidden in the
        # dump, so the last two bytes are compared).
        $safeTails = @()
        if ($prefs -match '<string name="bt_safe_devices">([^<]*)</string>') {
            $safeJson = [System.Net.WebUtility]::HtmlDecode($Matches[1]) | ConvertFrom-Json
            $safeTails = @($safeJson.PSObject.Properties.Name | Where-Object { $_.Length -eq 17 } | ForEach-Object { $_.ToUpper().Substring(12) })
        }
        $bondedTails = @()
        $inBonded = $false
        $bondedSection = $false
        foreach ($line in ($bt -split "`n")) {
            if ($line -match '^\s*Bonded devices:') { $inBonded = $true; $bondedSection = $true; continue }
            if ($inBonded) {
                if ($line -match '((?:[0-9A-FX]{2}:){4}[0-9A-F]{2}:[0-9A-F]{2})') { $bondedTails += $Matches[1].ToUpper().Substring(12) }
                elseif ($line -notmatch '^\s+\S') { $inBonded = $false }
            }
        }
        if ($btOn -and $safeTails.Count -gt 0 -and -not $bondedSection) {
            # No "Bonded devices:" section at all (an empty one is fine): this phone's dump is laid out
            # differently, and passing here would prove nothing.
            Check 'Every paired Bluetooth device is on the safe list' $false 'cannot verify: no "Bonded devices:" section in dumpsys bluetooth_manager'
        } else {
            $strangers = @($bondedTails | Where-Object { $_ -notin $safeTails })
            Check 'Every paired Bluetooth device is on the safe list' ($strangers.Count -eq 0) ("paired: $($bondedTails.Count), on the list: $($safeTails.Count)" + $(if ($strangers.Count) { ", not on it: ..." + ($strangers -join ', ...') } else { '' }))
        }
    }
    Info "Bluetooth: $($btLine.detail)"
}
elseif ($btLine.status -eq 'FAIL') { Check 'Bluetooth held off after an unknown device' ((-not $btOn) -and (Restricted 'no_bluetooth')) $btLine.detail }
elseif ($btLine.detail -eq 'Allowed by policy') { Info 'Bluetooth is left as the phone has it (policy).' }
else { Check 'Bluetooth is off' (-not $btOn) }

# USB: charging and headphones only, unless Admin opened file transfer for a while.
$usbLine = @($report.lines | Where-Object { $_.area -eq 'USB' }) | Select-Object -First 1
if ($open['usbTransfer']) { Check 'USB file transfer open from Admin' (-not (Restricted 'no_usb_file_transfer')) }
elseif ($usbLine.detail -match 'no file transfer|No file transfer') { Check 'USB file transfer blocked' (Restricted 'no_usb_file_transfer') }
if (-not $open['usbTransfer'] -and $usbLine.detail -match 'no USB drives|do not mount') { Check 'USB drives and memory cards blocked' (Restricted 'no_physical_media') }
# Location must really be on, not just allowed: Maps needs a GPS fix.
$locMode = (Sh 'settings get secure location_mode').Trim()
$locLine = @($report.lines | Where-Object { $_.area -eq 'Radios' -and $_.item -eq 'Location' }) | Select-Object -First 1
if ($locLine -and $locLine.detail -match '^On') { Check 'Location is really on' ($locMode -ne '0') "location_mode=$locMode" }
elseif ($locLine) { Check 'Location is off as the policy asks' ($locMode -eq '0') "location_mode=$locMode" }

# ------------------------------------------------------------------ animations
$animLine = @($report.lines | Where-Object { $_.area -eq 'Animations' }) | Select-Object -First 1
if ($animLine -and $animLine.item -ne 'Left as the phone has them') {
    $scales = foreach ($k in 'window_animation_scale', 'transition_animation_scale', 'animator_duration_scale') { (Sh "settings get global $k").Trim() }
    Check 'Animations off everywhere (all three speeds 0)' (@($scales | Where-Object { $_ -notin '0', '0.0' }).Count -eq 0) ("scales: " + ($scales -join ', '))
}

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
# The dialer and SMS app stop working (a setup screen in front of the dialpad or the chats) when
# any phone, SMS, call log or contacts permission they ask for is missing.
$telephony = 'CALL_PHONE', 'READ_PHONE_STATE', 'READ_PHONE_NUMBERS', 'ANSWER_PHONE_CALLS', 'ADD_VOICEMAIL', 'USE_SIP',
    'ACCEPT_HANDOVER', 'READ_CALL_LOG', 'WRITE_CALL_LOG', 'PROCESS_OUTGOING_CALLS', 'SEND_SMS', 'RECEIVE_SMS', 'READ_SMS',
    'RECEIVE_MMS', 'RECEIVE_WAP_PUSH', 'READ_CELL_BROADCASTS', 'READ_CONTACTS', 'WRITE_CONTACTS', 'GET_ACCOUNTS'
foreach ($role in 'Phone', 'Messages', 'Contacts') {
    if (-not $allowed[$role]) { continue }
    $d = Sh "dumpsys package $($allowed[$role])"
    # ADD_VOICEMAIL lives under com.android.voicemail.permission, the rest under android.permission.
    $missing = @($telephony | Where-Object { $d -match ("\.permission\." + $_ + ": granted=false") })
    Check "$role has every phone, SMS and contacts permission it asks for" ($missing.Count -eq 0) ("missing: " + ($missing -join ', '))
}
if ($allowed['Phone']) {
    $bt = Granted $allowed['Phone'] 'BLUETOOTH_CONNECT'; if ($null -ne $bt) { Check 'Phone can use Bluetooth headsets and car kits' ($bt -eq $true) }
    $cam = Granted $allowed['Phone'] 'CAMERA'; if ($null -ne $cam) { Check 'Phone has no camera' ($cam -eq $false) }
}
if ($playStore) {
    $asks = @($report.lines | Where-Object { $_.item -eq 'New permission requests' -and $_.detail -eq 'Your apps ask the normal way' }).Count -gt 0
    Check 'Your apps ask for permissions the normal way' $asks
} else {
    $autoDeny = @($report.lines | Where-Object { $_.item -eq 'New permission requests' -and $_.detail -eq 'Denied automatically' }).Count -gt 0
    Check 'New permission requests are denied automatically' $autoDeny
}

# ------------------------------------------------------------------ blocklist, browser, breaks
if ($playStore) {
    $blockedNow = @()
    foreach ($p in @($policyJson.blocked.packages | Where-Object { $_ -notmatch '\*' })) {
        $listed = Sh "pm list packages $p"
        if ($listed -match ("(?m)^package:" + [regex]::Escape($p) + "\s*$")) { $blockedNow += $p }
    }
    # Blocked apps that came with the phone stay installed but hidden; check none can open.
    $openable = @($blockedNow | Where-Object { -not ((Sh "monkey -p $_ -c android.intent.category.LAUNCHER 1") -match 'No activities found') })
    Check 'No blocked app can open' ($openable.Count -eq 0) ($(if ($openable.Count) { 'Can open: ' + ($openable -join ', ') } else { "$($blockedNow.Count) blocked apps on the phone, all hidden" }))
    $browserLine = @($report.lines | Where-Object { $_.area -eq 'Browser' }) | Select-Object -First 1
    if ($browserInstalled) { Check "$browser has the blocked sites" ($browserLine.status -eq 'OK') $browserLine.detail }
    else { Info "$browser is not installed yet; install it from Play Store." }
    $usageOp = Sh "appops get $Keeper GET_USAGE_STATS"
    Check 'Keeper has usage access (internet breaks)' ($usageOp -match 'allow') "$usageOp  Fix: adb shell appops set $Keeper GET_USAGE_STATS allow"
    $breakLine = @($report.lines | Where-Object { $_.area -eq 'Breaks' }) | Select-Object -First 1
    if ($breakLine) { Check 'Internet breaks are running' ($breakLine.status -eq 'OK') $breakLine.detail }
}

# ------------------------------------------------------------------ summary
Write-Host ''
Write-Host ("{0} passed, {1} failed" -f $script:passed, $script:failed) -ForegroundColor $(if ($script:failed) { 'Red' } else { 'Green' })
exit $script:failed
