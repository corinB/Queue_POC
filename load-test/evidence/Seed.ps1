#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$OutputDirectory,
    [DateTimeOffset]$StartAt = [DateTimeOffset]::UtcNow,
    [string]$ApiBase = 'http://127.0.0.1:18180',
    [string]$OpsBase = 'http://127.0.0.1:18181',
    [ValidateRange(1,2147483647)][int]$NormalTotal = 24000,
    [ValidateRange(1,2147483647)][int]$QueueTotal = 100,
    [ValidateRange(1,2147483647)][int]$RefundTotal = 1900,
    [ValidateRange(1,300)][int]$ReadyTimeoutSeconds = 60,
    [switch]$Stage3,
    [ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string]$RunId
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Common.ps1"
if ($Stage3 -and !$RunId) { throw 'Stage3 seed requires RunId' }

[void](New-Item -ItemType Directory -Force $OutputDirectory)
$seedPath = Join-Path $OutputDirectory 'seed.json'
if (Test-Path -LiteralPath $seedPath) { throw "Seed already exists: $seedPath" }

$now = [DateTimeOffset]::UtcNow
# Screening registration compares the event timestamps with persisted PostgreSQL values.
$eventTimeFormat = "yyyy-MM-dd'T'HH:mm:ss.fff'Z'"
$invariantCulture = [System.Globalization.CultureInfo]::InvariantCulture
$open = $now.UtcDateTime.AddSeconds(-5).ToString($eventTimeFormat, $invariantCulture)
$close = $StartAt.UtcDateTime.AddMinutes(80).ToString($eventTimeFormat, $invariantCulture)
$screeningTime = $StartAt.UtcDateTime.AddMinutes(140).ToString($eventTimeFormat, $invariantCulture)
if ($StartAt.AddMinutes(80) -le $now) { throw 'The planned screening would already be closed' }

$allocations = [ordered]@{ queueA = $QueueTotal; queueB = $QueueTotal; normalA = $NormalTotal
    normalB = $NormalTotal; refund = $RefundTotal }
$screenings = [ordered]@{}
$events = [ordered]@{}
foreach ($role in $allocations.Keys) {
    $screenings[$role] = [guid]::NewGuid().ToString()
    $events[$role] = [ordered]@{
        eventId = [guid]::NewGuid().ToString()
        eventType = 'ScreeningScheduled'
        schemaVersion = 1
        occurredAt = $now.UtcDateTime.ToString($eventTimeFormat, $invariantCulture)
        screeningId = $screenings[$role]
        opensAt = $open
        closesAt = $close
        startsAt = $screeningTime
        totalAllocation = $allocations[$role]
    }
}
$seed = [ordered]@{ plannedStartAt = $StartAt.UtcDateTime.ToString('o'); screenings = $screenings; events = $events }
if ($Stage3) { $seed.stage = 3; $seed.runId = $RunId }
Save-EvidenceJson $seedPath $seed

$messages = foreach ($event in $events.Values) {
    '{0}={1}' -f $event.screeningId, ($event | ConvertTo-Json -Compress)
}
$messages | docker @ComposeArgs exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:19092 --topic screenings.v1 --property parse.key=true --property key.separator== --sync
if ($LASTEXITCODE -ne 0) { throw "Kafka seed publication failed; planned event IDs are in $seedPath" }

$deadline = [DateTimeOffset]::UtcNow.AddSeconds($ReadyTimeoutSeconds)
$lastFailure = ''
do {
    $ready = [ordered]@{}
    $booking = @{}
    if ($Stage3) {
        $ids = ConvertTo-Json -InputObject @($screenings.Values) -Compress
        $script = @'
local result = {}
for _, id in ipairs(cjson.decode(ARGV[1])) do
    result[id] = redis.call('HMGET', 'booking:screening:' .. id .. ':admission',
        'capacity', 'checkoutCount', 'waitingLimit', 'opensAt', 'closesAt')
end
return cjson.encode(result)
'@ -replace '\r?\n', ' '
        $raw = docker @ComposeArgs exec -T redis redis-cli --raw EVAL_RO $script 0 $ids
        if ($LASTEXITCODE -eq 0) {
            $booking = $raw | ConvertFrom-Json -AsHashtable -DateKind String
        }
    }
    foreach ($role in $screenings.Keys) {
        $id = $screenings[$role]
        try {
            $public = Invoke-RestMethod "$ApiBase/api/v1/screenings/$id" -TimeoutSec 3
            $ops = Invoke-RestMethod "$OpsBase/ops/v1/screenings/$id" -TimeoutSec 3
            $bookingReady = !$Stage3
            if ($Stage3 -and $booking[$id] -and $booking[$id][0]) {
                $bookingReady = [int]$booking[$id][0] -eq $ops.capacity -and $booking[$id][1] -eq '0' -and
                    [int]$booking[$id][2] -gt 0 -and
                    [long]$booking[$id][3] -eq ([DateTimeOffset]$events[$role].opensAt).ToUnixTimeMilliseconds() -and
                    [long]$booking[$id][4] -eq ([DateTimeOffset]$events[$role].closesAt).ToUnixTimeMilliseconds()
            }
            if ($public.ready -and $public.acceptingEntries -and $bookingReady -and $ops.scheduleCheck -eq 'MATCHED' -and
                $ops.totalQuantity -eq $allocations[$role] -and $ops.availableQuantity -eq $allocations[$role] -and
                $ops.soldQuantity -eq 0 -and $ops.heldQuantity -eq 0 -and $ops.admittedCount -eq 0 -and
                $ops.capacity -gt 0) {
                $ready[$role] = @{ public = $public; operations = $ops }
                if ($Stage3) { $ready[$role].bookingAdmission = $booking[$id] }
            } else {
                $lastFailure = "$role is not ready or does not match its expected initial state"
            }
        } catch { $lastFailure = "$role $($_.Exception.Message)" }
    }
    if ($ready.Count -eq $screenings.Count) { break }
    Start-Sleep -Seconds 1
} while ([DateTimeOffset]::UtcNow -lt $deadline)
Save-EvidenceJson (Join-Path $OutputDirectory 'seed-readiness.json') $ready
if ($ready.Count -ne $screenings.Count) { throw "Screening readiness timed out. $lastFailure" }
Save-EvidenceJson (Join-Path $OutputDirectory 'screenings.json') $screenings
$screenings | ConvertTo-Json -Compress
