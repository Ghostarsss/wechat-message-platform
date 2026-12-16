# Read-only WeRC connectivity check (PowerShell). Never prints the token.
$Base = if ($env:WERC_BASE_URL) { $env:WERC_BASE_URL } else { "http://127.0.0.1:5031" }
if (-not $env:WERC_ACCOUNT_ID) { throw "set WERC_ACCOUNT_ID" }
if (-not $env:WERC_TOKEN) { throw "set WERC_TOKEN" }
$Headers = @{ Authorization = "Bearer $env:WERC_TOKEN" }
Write-Host "== health =="
Invoke-RestMethod "$Base/health"
Write-Host "== connections =="
Invoke-RestMethod "$Base/api/v1/connections?account_id=$env:WERC_ACCOUNT_ID" -Headers $Headers
Write-Host "== latest native message page =="
Invoke-RestMethod "$Base/api/v1/messages/native?account_id=$env:WERC_ACCOUNT_ID&after=-1&limit=1" -Headers $Headers
Write-Host "OK. next_cursor above is the current tail position."
