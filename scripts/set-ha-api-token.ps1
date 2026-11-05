# Saves a long-lived access token for the Home Assistant on the 8gigapi, on that Pi only
# (/etc/kitchen-ha/api_token, mode 600), so setup scripts there can call its API.
# Create the token in Home Assistant: your profile (bottom left) -> Security -> Long-lived access tokens -> Create token.
# Input is hidden; the token never leaves this window except over SSH to the Pi.
param([string]$PiHost = 'matt@192.168.4.98')

$sec = Read-Host -AsSecureString 'Paste the Home Assistant token, then press Enter'
$plain = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)).Trim()
if (-not $plain) { Write-Host 'No token entered; nothing changed.'; exit 1 }

# Kept simple on purpose: Windows PowerShell 5.1 mangles quotes passed to ssh. The trailing CRLF that the
# pipe adds is stripped by whatever reads the file.
$plain | ssh $PiHost "sudo mkdir -p /etc/kitchen-ha && sudo sh -c 'umask 077; cat > /etc/kitchen-ha/api_token' && echo token-saved"
$plain = $null
Write-Host 'Done. Tell Claude the token is saved.'
