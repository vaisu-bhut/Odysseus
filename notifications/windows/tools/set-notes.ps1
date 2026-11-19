<#
Gives the Calm Inbox widget the notes address and the notes desktop token without typing them
into the widget, and optionally a folder to keep each note in as a file. Writes a one-time setup
file that the widget reads (and deletes) the next time it starts; the widget then keeps the token
encrypted by Windows.

    powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws
    powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url ... -Folder "C:\Users\you\OneDrive\Notes"

Leave out -Token and the script asks for it without showing it, so it never lands in PowerShell's
history. (-Token <notes desktop token> still works, for scripts.)

For the local test server:  -Url http://127.0.0.1:8790
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [string]$Token = '',
    [string]$Folder = ''
)
if (-not $Token) {
    $secure = Read-Host -AsSecureString 'Notes desktop token'
    $Token = [System.Net.NetworkCredential]::new('', $secure).Password
}
if (-not $Token.Trim()) { Write-Host 'No token given; nothing saved.' -ForegroundColor Red; exit 1 }
$dir = Join-Path $env:APPDATA 'com.rajadi.lockdown.inbox'
New-Item -ItemType Directory -Force $dir | Out-Null
$setup = @{ url = $Url.Trim().TrimEnd('/'); token = $Token.Trim(); folder = $Folder.Trim() } | ConvertTo-Json -Compress
[System.IO.File]::WriteAllText((Join-Path $dir 'notes-setup.json'), $setup)
Write-Host "Saved. Start Calm Inbox (or quit it from the tray and start it again) to pick this up." -ForegroundColor Green
