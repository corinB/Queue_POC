$ErrorActionPreference = 'Stop'
$directory = Join-Path ([System.IO.Path]::GetTempPath()) "ticketing-seed-mock-$PID"
$queued = [System.Collections.Generic.List[object]]::new()
$redisReads = [ref]0
function docker {
    process {
        if ('redis' -in $args) {
            $redisReads.Value++
            if ('ticketing-load-stage3' -notin $args) { throw 'Stage3 seed used the wrong Compose project' }
            $values = @{}
            if ($redisReads.Value -gt 1) {
                foreach ($event in $queued) {
                    $values[$event.screeningId] = @('10','0','10000',
                        ([datetimeoffset]$event.opensAt).ToUnixTimeMilliseconds().ToString(),
                        ([datetimeoffset]$event.closesAt).ToUnixTimeMilliseconds().ToString())
                }
            }
            $global:LASTEXITCODE = 0
            $values | ConvertTo-Json -Compress
            return
        }
        if ('kafka:19092' -notin $args -or 'screenings.v1' -notin $args -or 'key.separator==' -notin $args) {
            throw 'Kafka command uses the wrong target or key delimiter'
        }
        $key, $value = $_ -split '=', 2
        $event = ConvertFrom-Json -InputObject $value -DateKind String
        if ($event.screeningId -ne $key) { throw 'Kafka key differs from the screening ID' }
        $queued.Add($event)
        $global:LASTEXITCODE = 0
    }
}
function Invoke-RestMethod($uri, $TimeoutSec) {
    $event = $queued.Find({ param($candidate) $candidate.screeningId -eq ($uri -split '/')[-1] })
    if (-not $event) { throw 'No matching seeded event' }
    @{ ready = $true; acceptingEntries = $true; scheduleCheck = 'MATCHED'; totalQuantity = $event.totalAllocation
        availableQuantity = $event.totalAllocation; soldQuantity = 0; heldQuantity = 0; admittedCount = 0; capacity = 10 }
}
$startAt = [DateTimeOffset]::FromUnixTimeMilliseconds([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()).AddMinutes(1).AddTicks(1234)
& "$PSScriptRoot/Seed.ps1" -OutputDirectory $directory -StartAt $startAt -ReadyTimeoutSeconds 1 > $null
$seedFile = Join-Path $directory 'seed.json'
$mapFile = Join-Path $directory 'screenings.json'
$readyFile = Join-Path $directory 'seed-readiness.json'
$map = ConvertFrom-Json -InputObject (Get-Content $mapFile -Raw) -AsHashtable
if ($queued.Count -ne 5 -or $map.Count -ne 5 -or @($queued.screeningId | Select-Object -Unique).Count -ne 5) {
    throw 'Expected five distinct Kafka keys and role mappings'
}
foreach ($event in $queued) {
    foreach ($time in @($event.occurredAt, $event.opensAt, $event.closesAt, $event.startsAt)) {
        if ($time -notmatch '^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$') {
            throw "Seed event time must have millisecond precision and explicit UTC: $time"
        }
    }
    if ($event.eventType -ne 'ScreeningScheduled' -or $event.schemaVersion -ne 1 -or $event.screeningId -notin $map.Values -or
        [DateTimeOffset]$event.opensAt -ge [DateTimeOffset]::UtcNow -or
        ([DateTimeOffset]$event.closesAt).ToUnixTimeMilliseconds() -ne $startAt.AddMinutes(80).ToUnixTimeMilliseconds() -or
        [DateTimeOffset]$event.closesAt -ge [DateTimeOffset]$event.startsAt) { throw 'Seed event violates the experiment contract' }
}
Remove-Item -LiteralPath @($seedFile, $mapFile, $readyFile)
$queued.Clear()
& "$PSScriptRoot/Seed.ps1" -Stage3 -RunId 'split-seed-test' -OutputDirectory $directory -StartAt $startAt -ReadyTimeoutSeconds 4 > $null
$splitSeed = Get-Content -Raw $seedFile | ConvertFrom-Json -AsHashtable
$splitReady = Get-Content -Raw $readyFile | ConvertFrom-Json -AsHashtable
if ($splitSeed.stage -ne 3 -or $splitSeed.runId -ne 'split-seed-test' -or $redisReads.Value -lt 2 -or
        @($splitReady.Values | Where-Object { $_.bookingAdmission[0] -eq '10' }).Count -ne 5) {
    throw 'Stage3 seed did not wait for all booking projections'
}
Remove-Item -LiteralPath @($seedFile, $mapFile, $readyFile)
Remove-Item -LiteralPath $directory
'five keyed seed messages, legacy readiness and delayed split readiness checks passed'
