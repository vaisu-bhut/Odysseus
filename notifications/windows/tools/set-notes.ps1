<#
Gives the Calm Inbox widget the notes address and the notes desktop token without typing them,
and optionally a folder to keep each note in as a file. Writes a one-time setup file that the
widget reads (and deletes) the next time it starts.

    powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws -Token <notes desktop token>
    powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url ... -Token ... -Folder "C:\Users\you\OneDrive\Notes"

For the local test server:  -Url http://127.0.0.1:8790
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$Token,
    [string]$Folder = ''
)
$dir = Join-Path $env:APPDATA 'com.rajadi.lockdown.inbox'
New-Item -ItemType Directory -Force $dir | Out-Null
$setup = @{ url = $Url.Trim().TrimEnd('/'); token = $Token.Trim(); folder = $Folder.Trim() } | ConvertTo-Json -Compress
[System.IO.File]::WriteAllText((Join-Path $dir 'notes-setup.json'), $setup)
Write-Host "Saved. Start Calm Inbox (or quit it from the tray and start it again) to pick this up." -ForegroundColor Green
