<#
Stores the messages service's secrets in AWS Systems Manager Parameter Store, encrypted
(SecureString, free standard tier). Asks for each value without showing it on screen.
Leave a value empty to keep what is already stored (or to skip that platform for now).

    powershell -ExecutionPolicy Bypass -File tools\put-secrets.ps1
    powershell -ExecutionPolicy Bypass -File tools\put-secrets.ps1 -GmailAccount work

The first form asks for everything, with the main Gmail account. -GmailAccount adds (or
replaces) one more Gmail account under that short name; it only asks for its refresh token,
from tools\gmail_login.py --label <name>. To disconnect an extra account later:
    aws ssm delete-parameter --name /calm-messages/gmail-refresh-token-<name>
then run this script again with no values (it restarts the service).

Needs the AWS CLI signed in to your account (aws configure). Uses the same region as Terraform.
#>
param(
    [string]$Name = 'calm-messages',
    [string]$Region = 'us-east-1',
    [string]$GmailAccount = ''
)
$Prefix = "/$Name/"

if ($GmailAccount) {
    if ($GmailAccount -cnotmatch '^[a-z0-9]{1,16}$' -or $GmailAccount -eq 'main') {
        Write-Host "-GmailAccount must be 1-16 lowercase letters or digits (and not 'main'), for example: work" -ForegroundColor Red
        exit 1
    }
    $names = [ordered]@{ "gmail-refresh-token-$GmailAccount" = "Gmail refresh token for '$GmailAccount' (from tools\gmail_login.py --label $GmailAccount)" }
} else {
    $names = [ordered]@{
        'inbox-token'          = 'Messages token (from notifications\server\tools\new_tokens.py)'
        'slack-signing-secret' = 'Slack app Signing Secret (Basic Information page)'
        'slack-user-token'     = 'Slack User OAuth Token, starts with xoxp- (OAuth & Permissions page)'
        'gmail-client-id'      = 'Google OAuth client ID'
        'gmail-client-secret'  = 'Google OAuth client secret'
        'gmail-refresh-token'  = 'Gmail refresh token of the main account (from tools\gmail_login.py)'
    }
}

foreach ($name in $names.Keys) {
    $secure = Read-Host -Prompt $names[$name] -AsSecureString
    $plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure))
    if ([string]::IsNullOrWhiteSpace($plain)) { Write-Host "  kept $name" -ForegroundColor DarkGray; continue }
    # The value goes through a file readable only by you, deleted right after, rather than on
    # the command line, where any program on the PC could read it in the process list.
    $tmp = [IO.Path]::Combine([IO.Path]::GetTempPath(), [IO.Path]::GetRandomFileName())
    try {
        [IO.File]::WriteAllText($tmp, $plain)
        & icacls $tmp /inheritance:r /grant:r "$($env:USERNAME):(R,W,D)" | Out-Null
        & aws ssm put-parameter --region $Region --name ($Prefix + $name) --type SecureString --overwrite --value "file://$tmp" | Out-Null
        if ($LASTEXITCODE -eq 0) { Write-Host "  saved $name" -ForegroundColor Green } else { Write-Host "  could not save $name" -ForegroundColor Red }
    } finally {
        Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        $plain = $null
    }
}
# A running function keeps the secrets it loaded; changing its description makes AWS start
# fresh copies, which read the new values.
& aws lambda update-function-configuration --region $Region --function-name $Name --description ("Secrets updated " + (Get-Date -Format s)) 2>&1 | Out-Null
if ($LASTEXITCODE -eq 0) { Write-Host "Done. The messages service restarted and uses the new values." -ForegroundColor Green }
else { Write-Host "Saved, but the function was not restarted (deploy it with terraform first). It picks them up when it next starts." -ForegroundColor Yellow }
