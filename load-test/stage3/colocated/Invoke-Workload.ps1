#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('smoke', 'pilot')][string] $Mode,
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string] $RunId,
    [Parameter(Mandatory)][string] $WorkDirectory,
    [switch] $PrepareOnly,
    [switch] $InspectOnly
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$Mode = $Mode.ToLowerInvariant()
$queueUsers = if ($Mode -eq 'smoke') { 10 } else { 5000 }
$queueVus = [int][Math]::Ceiling($queueUsers / 250.0)
$sourceRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$driver = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkDirectory)
$scriptMount = Join-Path $driver 'script'
$overlay = Join-Path $driver 'Run.Docker.ps1'
$composeOverlay = Join-Path $PSScriptRoot 'compose.yaml'
$project = $env:TICKETING_LOAD_COMPOSE_PROJECT
$imageRef = 'grafana/k6:2.0.0'
$baseUrl = 'http://nginx:8080'
$pgUrl = 'http://host.docker.internal:18184'
$opsUrl = 'http://host.docker.internal:18181'
$remoteWrite = 'http://prometheus:9090/api/v1/write'

function Replace-Once([string] $Content, [string] $Old, [string] $New) {
    $count = [regex]::Matches($Content, [regex]::Escape($Old)).Count
    if ($count -ne 1) { throw "Expected exactly one source anchor, found $count for: $Old" }
    return $Content.Replace($Old, $New)
}

New-Item -ItemType Directory -Force -Path $scriptMount | Out-Null
$originalWorkload = Join-Path $sourceRoot 'k6/stage1.js'
$originalSchedule = Join-Path $sourceRoot 'k6/schedule.mjs'
$workloadText = [IO.File]::ReadAllText($originalWorkload).Replace("`r`n", "`n")
$workloadText = Replace-Once $workloadText 'function localUrl(value) {' @'
const stage3Docker = stage3 && __ENV.STAGE3_DOCKER_PILOT === 'true';
const dockerTargets = new Set(['http://nginx:8080', 'http://host.docker.internal:18184', 'http://host.docker.internal:18181']);
function localUrl(value) {
    if (stage3Docker && dockerTargets.has(value)) return value;
'@
$workloadText = Replace-Once $workloadText 'const destinationPort = Number(/^http:\/\/127\.0\.0\.1:(\d+)(?:\/|$)/.exec(req.url)?.[1]);' @'
const portPattern = stage3Docker
        ? /^http:\/\/(?:nginx|host\.docker\.internal|127\.0\.0\.1):(\d+)(?:\/|$)/
        : /^http:\/\/127\.0\.0\.1:(\d+)(?:\/|$)/;
    const destinationPort = Number(portPattern.exec(req.url)?.[1]);
'@
[IO.File]::WriteAllText((Join-Path $scriptMount 'stage1.js'), $workloadText)
[IO.File]::Copy($originalSchedule, (Join-Path $scriptMount 'schedule.mjs'), $true)

$originalRunner = Join-Path $sourceRoot 'Run.ps1'
$runnerText = [IO.File]::ReadAllText($originalRunner).Replace("`r`n", "`n")
$runnerText = $runnerText.Replace('$PSScriptRoot', '$loadTestRoot')
$runnerText = Replace-Once $runnerText '$workRoot = if ($Stage3)' @'
if (!$pilot -or !$Stage3 -or $Mode -cne $pilot.mode -or $RunId -cne $pilot.runId -or
    $QueueUsers -ne $pilot.queueUsers -or $WarmupSeconds -ne 30 -or !$Trace -or $TracePackets) {
    throw 'This generated overlay requires the Stage3 colocated smoke or 5000-user pilot configuration.'
}
$loadTestRoot = $pilot.sourceRoot
$workRoot = if ($Stage3)
'@
$runnerText = Replace-Once $runnerText '$k6 = (Get-Command k6.exe -ErrorAction Stop).Source' '$docker = $pilot.docker'
$runnerText = Replace-Once $runnerText '$apps = Join-Path $loadTestRoot "$workRoot/apps/processes.json"' '$apps = Join-Path $pilot.appsDir ''processes.json'''
$runnerText = Replace-Once $runnerText 'k6 = (& $k6 version | Out-String).Trim()' 'k6 = $pilot.version'
$runnerText = Replace-Once $runnerText '. "$loadTestRoot/stage2/Observe.ps1"' @'
. "$loadTestRoot/stage2/Observe.ps1"
    $stage2Compose += '-f', $pilot.composeOverlay
    function Get-Stage3NodeMetrics {
        foreach ($port in 18185,18186) {
            $before = [DateTimeOffset]::UtcNow.ToString('o')
            $body = & $docker @stage2Compose exec -T nginx wget -q -T 5 -O - "http://127.0.0.1:$port/actuator/prometheus"
            if ($LASTEXITCODE -ne 0 -or !($body -match '^jvm_memory_used_bytes\{')) {
                throw "Booking metrics missing in the nginx container at port $port"
            }
            $metrics = @($body | Where-Object { $_ -match '^ticketing_admission_poll_(rank_lookups|operations)_total\{' })
            [ordered]@{ port = $port; requestedAt = $before; receivedAt = [DateTimeOffset]::UtcNow.ToString('o'); samples = $metrics }
        }
    }
'@
$runnerText = Replace-Once $runnerText '$metadata.admissionObservation = @(Get-Stage3NodeMetrics)' @'
$metadata.admissionObservation = @(Get-Stage3NodeMetrics)
        $metadata.k6Placement = [ordered]@{
            kind = 'docker'; network = $pilot.network; image = $pilot.imageRef; imageId = $pilot.imageId
            containerName = $pilot.containerName; baseUrl = $pilot.baseUrl; pgUrl = $pilot.pgUrl; opsUrl = $pilot.opsUrl
            prometheusRemoteWrite = $pilot.remoteWrite; files = $pilot.hashes
            hostProcessSamples = 'Windows JVMs and the Windows Docker CLI process'
        }
        $metadata.bookingMetricsPlacement = 'nginx container loopback ports 18185 and 18186'
'@
$runnerText = Replace-Once $runnerText "BASE_URL = 'http://127.0.0.1:18180'; PG_URL = 'http://127.0.0.1:18184'; OPS_URL = 'http://127.0.0.1:18181'" @'
BASE_URL = $pilot.baseUrl; PG_URL = $pilot.pgUrl; OPS_URL = $pilot.opsUrl
    STAGE3_DOCKER_PILOT = 'true'
'@
$runnerText = Replace-Once $runnerText "K6_PROMETHEUS_RW_SERVER_URL = 'http://127.0.0.1:19090/api/v1/write'" 'K6_PROMETHEUS_RW_SERVER_URL = $pilot.remoteWrite'
$runnerText = Replace-Once $runnerText @'
if ($traceEnabled) {
    . "$loadTestRoot/stage3/Diagnostics.ps1"
'@ @'
$containerArguments = @('create', '--pull=never', '--name', $pilot.containerName,
    '--label', "ticketing.pilot.run=$RunId", '--network', $pilot.network,
    '--mount', "type=bind,source=$($pilot.scriptMount),target=/pilot-script,readonly",
    '--mount', "type=bind,source=$run,target=/pilot-run", '--workdir', '/pilot-run', '--user', '0:0')
foreach ($entry in ($environment.GetEnumerator() | Sort-Object Key)) {
    $containerArguments += '--env', "$($entry.Key)=$($entry.Value)"
}
$containerArguments += $pilot.imageId, 'run', '--include-system-env-vars', '--no-color', '--quiet', '--log-format=raw',
    '--log-output=file=audit.log', '--out=experimental-prometheus-rw', '/pilot-script/stage1.js'
$created = & $docker @containerArguments
if ($LASTEXITCODE -ne 0 -or @($created).Count -ne 1 -or $created -cnotmatch '^[0-9a-f]{64}$') {
    throw "Creating the owned k6 container failed: $($pilot.containerName)"
}
$pilot.containerId = $created
$metadata.k6Placement.containerId = $created
Save-Metadata
if ($traceEnabled) {
    . "$loadTestRoot/stage3/Diagnostics.ps1"
'@
$runnerText = Replace-Once $runnerText @'
$entry = Join-Path $loadTestRoot 'k6/stage1.js'
$arguments = @('run', '--no-color', '--quiet', '--log-format=raw', '--log-output=file=audit.log',
    '--out=experimental-prometheus-rw', "`"$entry`"")
$load = Start-Process -FilePath $k6 -ArgumentList $arguments -WorkingDirectory $run -Environment $environment `
'@ @'
$arguments = @('start', '--attach', $pilot.containerId)
$load = Start-Process -FilePath $docker -ArgumentList $arguments -WorkingDirectory $run `
'@
$runnerText = Replace-Once $runnerText '$metadata.k6Pid = $load.Id' '$metadata.k6Placement.dockerClientPid = $load.Id'
$runnerText = Replace-Once $runnerText 'k6 PID $($load.Id)' 'k6 container $($pilot.containerId), Docker client PID $($load.Id)'
$runnerText = Replace-Once $runnerText '$processIds = @($load.Id) + @((Get-Content -Raw -LiteralPath $apps | ConvertFrom-Json).pid)' @'
$hostApps = Get-Content -Raw -LiteralPath $apps | ConvertFrom-Json | Where-Object placement -eq 'host'
$processIds = @($load.Id) + @($hostApps.pid)
'@
$runnerText = Replace-Once $runnerText @'
    $metadata.k6Exit = $load.ExitCode
    if ($load.ExitCode -ne 0) { throw "k6 exited with code $($load.ExitCode); see $run" }
'@ @'
    $metadata.k6Placement.dockerClientExit = $load.ExitCode
    $containerState = Save-PilotContainerState $run
    if ($containerState.Status -ne 'exited') { throw "k6 container did not exit; see $run" }
    $metadata.k6Exit = [int]$containerState.ExitCode
    if ($metadata.k6Exit -ne 0 -or $load.ExitCode -ne 0) {
        throw "k6 container exited with $($metadata.k6Exit), Docker client with $($load.ExitCode); see $run"
    }
'@
$runnerText = Replace-Once $runnerText @'
    if (!$load.HasExited) {
        Stop-Process -Id $load.Id -ErrorAction SilentlyContinue
        $load.WaitForExit(10000) | Out-Null
    }
'@ @'
    if (!$load.HasExited -or !$containerState -or $containerState.Status -ne 'exited') {
        & $docker stop --time 5 $pilot.containerId | Out-Null
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "Could not stop k6 container $($pilot.containerId); cleanup will retry removal."
        }
        if (!$load.WaitForExit(10000)) { Stop-Process -Id $load.Id -ErrorAction SilentlyContinue }
        try {
            $containerState = Save-PilotContainerState $run
            if ($containerState.Status -eq 'exited') { $metadata.k6Exit = [int]$containerState.ExitCode }
        } catch { Write-Warning $_.Exception.Message }
    }
'@
[IO.File]::WriteAllText($overlay, $runnerText)

foreach ($path in @($PSCommandPath, $overlay)) {
    $tokens = $null
    $parseErrors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($path, [ref]$tokens, [ref]$parseErrors)
    if ($parseErrors) { throw "$path contains PowerShell parse errors: $($parseErrors -join ', ')" }
}
$hashes = [ordered]@{}
foreach ($path in @($PSCommandPath, $originalRunner, $overlay, $originalWorkload,
    (Join-Path $scriptMount 'stage1.js'), $originalSchedule, (Join-Path $scriptMount 'schedule.mjs'))) {
    $key = [IO.Path]::GetRelativePath($sourceRoot, $path).Replace('\', '/')
    $hashes[$key] = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
}
$mountedSchedule = [IO.Path]::GetRelativePath($sourceRoot, (Join-Path $scriptMount 'schedule.mjs')).Replace('\', '/')
if ($hashes['k6/schedule.mjs'] -ne $hashes[$mountedSchedule]) { throw 'Mounted schedule differs from the original.' }
if ($PrepareOnly) {
    $hashes | ConvertTo-Json -Depth 4
    return
}

$docker = (Get-Command docker.exe -CommandType Application -ErrorAction Stop).Source
$imageId = & $docker image inspect --format '{{.Id}}' $imageRef
if ($LASTEXITCODE -ne 0 -or @($imageId).Count -ne 1 -or $imageId -cnotmatch '^sha256:[0-9a-f]{64}$') {
    throw "Required local image is unavailable: $imageRef"
}
if ($InspectOnly) {
    $mockScreenings = '{"queueA":"qa","queueB":"qb","normalA":"na","normalB":"nb","refund":"r"}'
    & $docker run --pull=never --rm --network none --env "MODE=$Mode" --env "RUN_ID=$RunId" --env STAGE3=true `
        --env STAGE3_DOCKER_PILOT=true --env STAGE3_TRACE=true --env "QUEUE_USERS=$queueUsers" --env WARMUP_SECONDS=30 `
        --env "QUEUE_VUS=$queueVus" --env "SCREENINGS=$mockScreenings" --env "BASE_URL=$baseUrl" `
        --env "PG_URL=$pgUrl" --env "OPS_URL=$opsUrl" `
        --mount "type=bind,source=$scriptMount,target=/pilot-script,readonly" `
        $imageId inspect --include-system-env-vars /pilot-script/stage1.js
    if ($LASTEXITCODE -ne 0) { throw 'Mounted k6 initialization failed.' }
    return
}

if ($project -cnotmatch '^ticketing-load-stage3-colocated-[a-z0-9][a-z0-9_-]*$') {
    throw 'TICKETING_LOAD_COMPOSE_PROJECT must identify the isolated ticketing-load-stage3-colocated project.'
}
if (!$env:TICKETING_PILOT_APPS_DIR) { throw 'Set TICKETING_PILOT_APPS_DIR to the isolated Stage3 manifests.' }
$appsDir = (Resolve-Path -LiteralPath $env:TICKETING_PILOT_APPS_DIR).Path
foreach ($file in @('processes.json', 'runtime.json')) {
    if (!(Test-Path -LiteralPath (Join-Path $appsDir $file) -PathType Leaf)) { throw "Missing $file in $appsDir" }
}
$apps = @(Get-Content -LiteralPath (Join-Path $appsDir 'processes.json') -Raw | ConvertFrom-Json)
if ($apps.Count -ne 6 -or @($apps | Where-Object placement -eq 'host').Count -ne 4 -or
    @($apps | Where-Object placement -eq 'docker').Count -ne 2) {
    throw 'Expected four Windows JVMs and two Docker JVMs in the Stage3 colocated process manifest.'
}
if (!(Test-Path -LiteralPath $composeOverlay -PathType Leaf)) { throw "Missing colocated Compose overlay: $composeOverlay" }
$network = "$($project)_default"
$networkName = & $docker network inspect --format '{{.Name}}' $network
if ($LASTEXITCODE -ne 0 -or $networkName -cne $network) { throw "Compose network is unavailable: $network" }
$version = & $docker run --pull=never --rm --network none $imageId version
if ($LASTEXITCODE -ne 0 -or ($version -join ' ') -notmatch '^k6 v2\.0\.0(?:\+[0-9A-Za-z.-]+)?(?:\s|$)') {
    throw "Unexpected k6 version from $($imageId): $version"
}

$pilot = @{
    sourceRoot = $sourceRoot; scriptMount = $scriptMount; appsDir = $appsDir; composeOverlay = $composeOverlay
    mode = $Mode; runId = $RunId; queueUsers = $queueUsers
    docker = $docker; network = $network; imageRef = $imageRef; imageId = $imageId
    containerName = "$RunId-k6"; containerId = $null; version = ($version -join ' ')
    baseUrl = $baseUrl; pgUrl = $pgUrl; opsUrl = $opsUrl; remoteWrite = $remoteWrite; hashes = $hashes
}

function Save-PilotContainerState([string] $Run) {
    $state = & $pilot.docker inspect --type container --format '{{json .State}}' $pilot.containerId
    if ($LASTEXITCODE -ne 0 -or @($state).Count -ne 1) { throw 'Could not read the owned k6 container state.' }
    Set-Content -LiteralPath (Join-Path $Run 'k6-container-state.json') -Value $state -Encoding utf8
    return ($state | ConvertFrom-Json)
}

Push-Location (Split-Path -Parent $sourceRoot)
try {
    & $overlay -Stage3 -Mode $Mode -QueueUsers $queueUsers -WarmupSeconds 30 -RunId $RunId -Trace
} finally {
    if ($pilot.containerId) {
        & $pilot.docker rm --force $pilot.containerId | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Could not remove owned k6 container $($pilot.containerId)." }
    }
    Pop-Location
}
