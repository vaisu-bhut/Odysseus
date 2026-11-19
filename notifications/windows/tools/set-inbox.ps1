<#
Gives the Calm Inbox widget its inbox address and desktop token without typing them into the
widget. Writes a one-time setup file that the widget reads (and deletes) the next time it starts;
the widget then keeps the token encrypted by Windows.

    powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws

Leave out -Token and the script asks for it without showing it, so it never lands in PowerShell's
history. (-Token <desktop token> still works, for scripts.)

For the local test server:  -Url http://127.0.0.1:8787
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [string]$Token = '',
    [switch]$NoNotifications
)
if (-not $Token) {
    $secure = Read-Host -AsSecureString 'Desktop token'
    $Token = [System.Net.NetworkCredential]::new('', $secure).Password
}
if (-not $Token.Trim()) { Write-Host 'No token given; nothing saved.' -ForegroundColor Red; exit 1 }
$dir = Join-Path $env:APPDATA 'com.rajadi.lockdown.inbox'
New-Item -ItemType Directory -Force $dir | Out-Null
$setup = @{ url = $Url.Trim().TrimEnd('/'); token = $Token.Trim(); notify = (-not $NoNotifications) } | ConvertTo-Json -Compress
[System.IO.File]::WriteAllText((Join-Path $dir 'setup.json'), $setup)
Write-Host "Saved. Start Calm Inbox (or quit it from the tray and start it again) to pick this up." -ForegroundColor Green
