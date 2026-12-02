# Saves a Readwise access token for the quote-of-the-day service on the Office Pi and restarts it.
# Get one at https://readwise.io/access_token. You paste it at the prompt (input is hidden); it is
# only written on the Pi (/etc/daily-quote/readwise_token, mode 600), never to this repo.
# With -UpdateEmailer it also replaces the old token in ~/pitools/Kindle_Highlight_Emailer.py.
param([string]$PiHost = 'pi@192.168.4.34', [switch]$UpdateEmailer)

$sec = Read-Host -AsSecureString 'Paste the Readwise access token, then press Enter'
$plain = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)).Trim()
if (-not $plain) { Write-Host 'No token entered; nothing changed.'; exit 1 }

$plain | ssh $PiHost "umask 077; cat > /etc/daily-quote/readwise_token && echo token-saved"
if ($UpdateEmailer) {
    # Swaps whatever token the emailer has for the new one, reading it from the file just written.
    ssh $PiHost "python3 -c `"import re,pathlib; p=pathlib.Path.home()/'pitools/Kindle_Highlight_Emailer.py'; t=open('/etc/daily-quote/readwise_token').read().strip(); s=p.read_text(); n=re.sub(r'Token [A-Za-z0-9]+', 'Token '+t, s); p.write_text(n); print('emailer-updated' if n!=s else 'emailer-unchanged')`""
}
$plain = $null
ssh $PiHost "sudo systemctl restart daily-quote && sleep 2 && curl -s -o /dev/null -w 'quote endpoint: %{http_code}\n' 'http://127.0.0.1:8767/quote?refresh=1'"
