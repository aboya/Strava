<#
.SYNOPSIS
  Проверяет, форсит ли Strava аттестацию для аккаунта.

  Логика (из байткода APK):
    - вход по email+паролю: POST oauth/internal/token, тело PasswordAuthBody;
    - шлём БЕЗ attestation_token и БЕЗ заголовка X-APP-ASSERTION;
    - смотрим ответ на маркеры из f490.authenticate:
        attestation_required  -> аккаунт форсят на аттестацию
        attestation_failed    -> аттестация требуется
        invalid_grant / 400   -> не форсят (это обычная ошибка кредов)
        200 + токен           -> не форсят (вошли)

.NOTES
  - Пароль — SecureString (спросит безопасно), в истории/логах не оседает.
  - client_id / client_secret / UserAgent / BaseUrl возьми из своего дампа flows_*
    (это креды приложения, не твои; в репозиторий не клади).
  - Форс ловится и с НЕВЕРНЫМ паролем: attestation_required приходит отдельно от
    invalid_grant, так что можно пробить фейковым паролем и не светить настоящий.
  - Живой запрос к Strava. Ответ в репозиторий и на устройство не клади.

.EXAMPLE
  .\check-attestation.ps1 -Email you@example.com -ClientId 2 -ClientSecret <из_дампа>
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$Email,
  [Parameter(Mandatory)][securestring]$Password,   # спросит, если не передать
  [Parameter(Mandatory)][int]$ClientId,            # из дампа
  [Parameter(Mandatory)][string]$ClientSecret,     # из дампа
  [string]$BaseUrl   = "https://cdn-1.strava.com/api/v3/",   # подтверди по дампу
  [string]$Path      = "oauth/internal/token",
  [string]$UserAgent = "Strava/489.9 (Android)",             # точный UA из дампа
  [switch]$ShowBody
)

$ErrorActionPreference = 'Stop'
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}

# SecureString -> plaintext только на момент запроса
$bstr  = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Password)
$plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
[Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)

$uri  = ($BaseUrl.TrimEnd('/') + '/' + $Path.TrimStart('/'))

# PasswordAuthBody БЕЗ attestation_token (recaptcha/mobile_device_id добавь из дампа при 400)
$body = @{
  email         = $Email
  password      = $plain
  client_id     = $ClientId
  client_secret = $ClientSecret
} | ConvertTo-Json -Compress

# НАМЕРЕННО без X-APP-ASSERTION и X-Strava-Attest-Install-ID
$headers = @{ 'User-Agent' = $UserAgent; 'Accept' = 'application/json' }

Write-Host "POST $uri" -ForegroundColor Cyan

$status = $null; $content = $null
try {
  $resp    = Invoke-WebRequest -Uri $uri -Method Post -Headers $headers `
                               -ContentType 'application/json' -Body $body -UseBasicParsing
  $status  = [int]$resp.StatusCode
  $content = $resp.Content
}
catch [System.Net.WebException] {              # Windows PowerShell 5.1
  $r = $_.Exception.Response
  if ($null -eq $r) { throw }
  $status  = [int]$r.StatusCode
  $content = (New-Object IO.StreamReader($r.GetResponseStream())).ReadToEnd()
}
catch {                                        # PowerShell 7 (HttpResponseException)
  try { $status = [int]$_.Exception.Response.StatusCode.value__ } catch {}
  $content = $_.ErrorDetails.Message
}
finally { $plain = $null; $body = $null }      # не держим пароль в памяти дольше нужного

Write-Host "HTTP $status"
if ($ShowBody) { Write-Host "--- body ---`n$content`n------------" }

if ($content -match 'attestation_required') {
  Write-Host "ФОРСЯТ: attestation_required" -ForegroundColor Red
}
elseif ($content -match 'attestation_failed') {
  Write-Host "ТРЕБУЕТСЯ аттестация: attestation_failed" -ForegroundColor Red
}
else {
  Write-Host "Маркеров аттестации нет — не форсят (обычный вход/ошибка кредов)" -ForegroundColor Green
}
