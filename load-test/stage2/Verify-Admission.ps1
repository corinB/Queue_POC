#Requires -Version 7.5
[CmdletBinding()]
param(
    [string]$OutputDirectory = (Join-Path $PSScriptRoot "../.work/stage2/admission-$([guid]::NewGuid())"),
    [ValidateSet('C', 'D')][string]$Cell = 'D',
    [switch]$InjectRedisReplyLoss
)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Observe.ps1"

function Assert-Admission([bool]$Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function Invoke-AdmissionHttp([int]$Port, [string]$Method, [string]$Path, [hashtable]$Headers = @{}, [string]$Body) {
    $request = @{ Method = $Method; Headers = $Headers; TimeoutSec = 5; SkipHttpErrorCheck = $true }
    if ($Body) {
        $request.ContentType = 'application/json'
        $request.Body = $Body
    }
    $response = Invoke-WebRequest "http://127.0.0.1:$Port$Path" @request
    @{ status = [int]$response.StatusCode; raw = $response.Content
        body = $response.Content | ConvertFrom-Json -AsHashtable -DateKind String }
}

function Add-WaitingEntry([int]$Port, [string]$Screening, [string]$Label) {
    $buyer = "$runId-$Label"
    $response = Invoke-AdmissionHttp $Port POST "/api/v1/screenings/$Screening/queue-entries" @{
        'X-Buyer-Id' = $buyer; 'Idempotency-Key' = "$buyer-join"
    }
    Assert-Admission ($response.status -eq 201 -and $response.body.entry.status -eq 'WAITING') "Queue join failed for $Label"
    @{ buyer = $buyer; token = $response.body.queueToken; entry = $response.body.entry }
}

function New-Poll($Entry, [string]$Label) {
    @{ path = "/api/v1/queue-entries/$($Entry.entry.entryId)/poll"
        headers = @{ 'X-Buyer-Id' = $Entry.buyer; 'X-Queue-Token' = $Entry.token; 'Idempotency-Key' = "$runId-$Label" }
        body = @{ requestedAt = [DateTimeOffset]::UtcNow.ToString('o') } | ConvertTo-Json -Compress }
}

function Submit-Poll([int]$Port, $Poll) {
    Invoke-AdmissionHttp $Port POST $Poll.path $Poll.headers $Poll.body
}

function Start-AdmissionPoll([System.Net.Http.HttpClient]$Client, [int]$Port, $Poll) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::Post, "http://127.0.0.1:$Port$($Poll.path)")
    foreach ($header in $Poll.headers.GetEnumerator()) { $request.Headers.Add($header.Key, $header.Value) }
    $request.Content = [System.Net.Http.StringContent]::new($Poll.body, [Text.Encoding]::UTF8, 'application/json')
    @{ request = $request; response = $Client.SendAsync($request, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead) }
}

function Get-PollKeyDigest($Poll) {
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData(
        [Text.Encoding]::UTF8.GetBytes($Poll.headers['Idempotency-Key']))).ToLowerInvariant()
}

function Read-PollResult($Entry, $Poll) {
    $digest = Get-PollKeyDigest $Poll
    $raw = Invoke-Stage2Redis HGET "ticket:entry:$($Entry.entry.entryId):poll:$digest" result
    Assert-Admission ([bool]$raw) 'Expected a committed Redis poll result'
    $raw | ConvertFrom-Json -AsHashtable -DateKind String
}

function Get-ApiEntry([int]$Port, $Entry) {
    Invoke-AdmissionHttp $Port GET "/api/v1/queue-entries/$($Entry.entry.entryId)" @{
        'X-Buyer-Id' = $Entry.buyer; 'X-Queue-Token' = $Entry.token
    }
}

$runId = "admission-$([guid]::NewGuid().ToString('N'))"
$startedAt = [DateTimeOffset]::UtcNow.ToString('o')
$nodes = @(Get-Stage2NodeMetrics $Cell)
$null = & "$PSScriptRoot/../evidence/Seed.ps1" -OutputDirectory $OutputDirectory -ApiBase 'http://127.0.0.1:18181'
$screenings = Get-Content -Raw -LiteralPath (Join-Path $OutputDirectory 'screenings.json') | ConvertFrom-Json
$screeningId = $screenings.queueA
$admissionKey = "ticket:screening:${screeningId}:admission"
$waitingKey = "ticket:screening:${screeningId}:waiting"
$capacity = [int](Invoke-Stage2Redis HGET $admissionKey capacity)
Assert-Admission ($capacity -ge 1 -and $capacity -le 10) "Unexpected screening capacity $capacity"

$stale = Add-WaitingEntry 18181 $screenings.queueB 'expiry-head'
for ($number = 1; $number -lt $capacity; $number++) {
    $holder = Add-WaitingEntry 18181 $screeningId "holder-$number"
    $admitted = Submit-Poll 18182 (New-Poll $holder "holder-$number")
    Assert-Admission ($admitted.status -eq 200 -and $admitted.body.status -eq 'ADMITTED') "Holder $number did not enter"
}
$head = Add-WaitingEntry 18181 $screeningId 'fifo-head'
$second = Add-WaitingEntry 18182 $screeningId 'fifo-second'
Start-Sleep -Milliseconds 10
$ordinaryPoll = New-Poll $second 'wait-renewal'
$waiting = Submit-Poll 18181 $ordinaryPoll
Assert-Admission ($waiting.status -eq 200 -and $waiting.body.status -eq 'WAITING' -and $waiting.body.position -eq 2) 'The second applicant advanced before the head'
Assert-Admission ([DateTimeOffset]$waiting.body.queueExpiresAt -gt [DateTimeOffset]$second.entry.queueExpiresAt) 'C06 did not renew the waiting deadline'
$waitingReplay = Submit-Poll 18182 $ordinaryPoll
Assert-Admission ($waitingReplay.status -eq 200 -and $waitingReplay.raw -ceq $waiting.raw) 'C06 replay changed across JVMs'

$wrongOwner = New-Poll $head 'wrong-owner'
$wrongOwner.headers['X-Buyer-Id'] = "$runId-unrelated"
$ownerDenied = Submit-Poll 18182 $wrongOwner
Assert-Admission ($ownerDenied.status -eq 404 -and $ownerDenied.body.code -eq 'NOT_FOUND') 'Wrong buyer was able to use the head entry'
$wrongToken = New-Poll $head 'wrong-token'
$wrongToken.headers['X-Queue-Token'] = 'wrong-queue-token'
$tokenDenied = Submit-Poll 18182 $wrongToken
Assert-Admission ($tokenDenied.status -eq 403 -and $tokenDenied.body.code -eq 'INVALID_TOKEN') 'Wrong token was able to use the head entry'

$headPoll = New-Poll $head 'fifo-head'
$secondPoll = New-Poll $second 'fifo-second'
if ($InjectRedisReplyLoss) {
    $arm = Invoke-WebRequest 'http://127.0.0.1:26381/arm' -Method Post -ContentType 'text/plain' `
        -Body (Get-PollKeyDigest $headPoll) -TimeoutSec 3
    Assert-Admission ($arm.StatusCode -eq 204) 'The Redis reply-loss proxy did not accept the poll key'
}
$client = [System.Net.Http.HttpClient]::new()
$client.Timeout = [TimeSpan]::FromSeconds(5)
$dropped = Start-AdmissionPoll $client 18181 $headPoll
$concurrent = Start-AdmissionPoll $client 18182 $secondPoll
try {
    $secondResponse = $concurrent.response.GetAwaiter().GetResult()
    try {
        $secondResult = @{ status = [int]$secondResponse.StatusCode; body = $secondResponse.Content.ReadAsStringAsync().GetAwaiter().GetResult() |
            ConvertFrom-Json -AsHashtable -DateKind String }
    } finally { $secondResponse.Dispose() }
    $headersOnly = $dropped.response.GetAwaiter().GetResult()
    try {
        $headStatus = [int]$headersOnly.StatusCode
        if ($InjectRedisReplyLoss) {
            $problem = $headersOnly.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
            Assert-Admission ($headStatus -eq 503 -and $problem.code -eq 'UNAVAILABLE') 'Redis reply loss did not return HTTP 503 UNAVAILABLE'
        } else {
            Assert-Admission ($headStatus -eq 200) 'Expected successful headers before discarding the first admission response body'
        }
    } finally { $headersOnly.Dispose() }
} finally {
    $concurrent.request.Dispose()
    $dropped.request.Dispose()
    $client.Dispose()
}
Assert-Admission ($secondResult.status -eq 200 -and $secondResult.body.status -eq 'WAITING') 'Only the head may take the last slot'

$commit = Read-PollResult $head $headPoll
Assert-Admission ($commit.status -eq 'ADMITTED' -and $commit.reservationId) 'The first poll did not leave an admission result in Redis'
if ($InjectRedisReplyLoss) {
    $proxy = Invoke-RestMethod 'http://127.0.0.1:26381/status' -TimeoutSec 3
    Assert-Admission ($proxy.state -eq 'dropped' -and $proxy.screeningId -eq $screeningId -and
        $proxy.entryId -eq $head.entry.entryId -and $proxy.reservationId -eq $commit.reservationId) 'Proxy did not witness dropping the committed admission reply'
}
$firstReplay = Submit-Poll 18182 $headPoll
Assert-Admission ($firstReplay.status -eq 200 -and $firstReplay.body.status -eq 'ADMITTED' -and
    $firstReplay.body.reservationId -eq $commit.reservationId) 'Admission replay differed across JVMs'
if (!$InjectRedisReplyLoss) {
    $secondReplay = Submit-Poll 18181 $headPoll
    Assert-Admission ($secondReplay.status -eq 200 -and $secondReplay.raw -ceq $firstReplay.raw) 'Admission replay body differed across JVMs'
}
$deadlineMs = ([DateTimeOffset]$firstReplay.body.purchaseDeadline).ToUnixTimeMilliseconds()
Assert-Admission ($deadlineMs -eq [long]$commit.purchaseDeadline) 'Replaying admission changed the first purchase deadline'
$owner = Invoke-Stage2Redis GET "ticket:buyer:$($head.buyer)"
$reservationEntry = Invoke-Stage2Redis GET "ticket:admitted:$($commit.reservationId)"
$deadlineIndex = Invoke-Stage2Redis ZSCORE ticket:admitted:deadlines $commit.reservationId
$admittedCount = [int](Invoke-Stage2Redis HGET $admissionKey checkoutCount)
$remaining = @(Invoke-Stage2Redis ZRANGE $waitingKey 0 -1)
Assert-Admission ($owner -eq $head.entry.entryId -and $reservationEntry -eq $owner -and [long]$deadlineIndex -eq $deadlineMs) 'The reservation and purchase deadline indexes disagree with the replay'
Assert-Admission ($admittedCount -eq $capacity -and $remaining.Count -eq 1 -and $remaining[0] -eq $second.entry.entryId) 'Checkout count or Redis FIFO membership is incorrect'

$expiry = [DateTimeOffset]$stale.entry.queueExpiresAt
$remainingMs = ($expiry.AddMilliseconds(100) - [DateTimeOffset]::UtcNow).TotalMilliseconds
if ($remainingMs -gt 0) { Start-Sleep -Milliseconds ([int]$remainingMs) }
$expired = Get-ApiEntry 18182 $stale
Assert-Admission ($expired.status -eq 200 -and $expired.body.status -eq 'ENDED' -and $expired.body.reason -eq 'EXPIRED') 'The other JVM did not observe the expired entry'
$expiredOwner = Invoke-Stage2Redis GET "ticket:buyer:$($stale.buyer)"
Assert-Admission (!$expiredOwner) 'The expired entry still owns the buyer key'

$report = [ordered]@{
    cell = $Cell; startedAt = $startedAt; finishedAt = [DateTimeOffset]::UtcNow.ToString('o'); nodes = $nodes
    screeningId = $screeningId; expiryScreeningId = $screenings.queueB; capacity = $capacity; checkoutCount = $admittedCount
    waitingRenewal = $waiting.body; admittedReplay = $firstReplay.body; otherApplicant = $secondResult.body
    expired = $expired.body; wrongOwnerStatus = $ownerDenied.status; wrongTokenStatus = $tokenDenied.status
    firstAdmissionHttpStatus = $headStatus; discardedHttpResponseBody = !$InjectRedisReplyLoss; proxy = $proxy
}
$reportPath = Join-Path $OutputDirectory 'admission-verification.json'
$report | ConvertTo-Json -Depth 12 | Set-Content -Encoding utf8 -LiteralPath $reportPath
$reportPath
