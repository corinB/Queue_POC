#Requires -Version 7.5
$ErrorActionPreference = 'Stop'
$loadTest = Split-Path $PSScriptRoot -Parent
$apps = Join-Path $loadTest 'Apps.ps1'
$build = Join-Path $loadTest 'Build.ps1'
$testOutput = Join-Path ([IO.Path]::GetTempPath()) "stage3-runtime-$([guid]::NewGuid())"
$fixtureJar = $PSCommandPath
$launches = [Collections.Generic.List[object]]::new()

function Assert-Equal($Actual, $Expected, [string] $Message) {
    if ($Actual -cne $Expected) { throw "${Message}: expected '$Expected', got '$Actual'" }
}

# Capture launcher arguments and manifests without starting listeners or a database.
function Get-ChildItem {
    param([string] $LiteralPath, [string] $Filter)
    if ($Filter -ne '*.jar' -or $LiteralPath.Replace('\', '/') -notlike '*/.work/stage3/build/*/libs') {
        throw "Unexpected Stage3 build search: $LiteralPath"
    }
    [pscustomobject]@{ FullName = $fixtureJar }
}

function Start-Process {
    param($FilePath, $ArgumentList, $Environment, $WorkingDirectory, $WindowStyle,
        [switch] $PassThru, $RedirectStandardOutput, $RedirectStandardError)
    $launches.Add([pscustomobject]@{ Arguments = $ArgumentList; Environment = $Environment })
    [pscustomobject]@{ Id = 70000 + $launches.Count; StartTime = [datetime]::UtcNow; HasExited = $false }
}

function Invoke-RestMethod { [pscustomobject]@{ status = 'UP' } }
function Invoke-WebRequest { [pscustomobject]@{ Content = 'jvm_memory_used_bytes' } }

try {
    Assert-Equal ((Get-Command $apps).Parameters.ContainsKey('Stage3')) $true 'Apps stage selection'
    Assert-Equal ((Get-Command $build).Parameters.ContainsKey('Stage3')) $true 'Build stage selection'
    & $apps -Action Start -Stage3 -ProcessDirectory $testOutput
    $processes = Get-Content (Join-Path $testOutput 'processes.json') -Raw | ConvertFrom-Json
    $runtime = Get-Content (Join-Path $testOutput 'runtime.json') -Raw | ConvertFrom-Json
    Assert-Equal ($processes.Count) 6 'Process count'
    Assert-Equal $runtime.stage 3 'Manifest stage'
    Assert-Equal $runtime.heapInitialMiB 512 'Total initial heap'
    Assert-Equal $runtime.heapMaximumMiB 2304 'Total maximum heap'
    Assert-Equal $runtime.dbConnectionLimit 30 'Application database pool total'
    Assert-Equal $runtime.checkoutCapacity 10 'Checkout capacity'
    Assert-Equal $runtime.displayCacheEnabled $false 'Display cache'
    Assert-Equal $runtime.screeningTimeCacheEnabled $false 'Screening time cache'
    $expected = '18181:ticket-availability-1:64m:512m:10,18182:ticket-availability-2:64m:512m:10,18183:payments:128m:512m:10,18184:fake-pg:128m:256m:0,18185:booking-1:64m:256m:0,18186:booking-2:64m:256m:0'
    $layout = ($processes | Sort-Object port | ForEach-Object { "$($_.port):$($_.name):$($_.initialHeap):$($_.heap):$($_.dbPoolSize)" }) -join ','
    Assert-Equal $layout $expected 'Per-process layout'
    foreach ($node in $processes) {
        $launch = $launches[$node.pid - 70001]
        Assert-Equal ($launch.Arguments -contains "-Xms$($node.initialHeap)") $true "Initial heap of $($node.name)"
        Assert-Equal ($launch.Arguments -contains "-Xmx$($node.heap)") $true "Maximum heap of $($node.name)"
        Assert-Equal ($launch.Arguments -contains "--server.port=$($node.port)") $true "Port of $($node.name)"
        Assert-Equal ($launch.Arguments -contains '--spring.datasource.hikari.maximum-pool-size=10') ($node.dbPoolSize -gt 0) "DB pool of $($node.name)"
        if ($node.name -like 'booking-*') {
            Assert-Equal ($launch.Arguments -contains '--ticketing.admission.checkout-capacity=10') $true 'Booking capacity flag'
            Assert-Equal $launch.Environment.TICKETING_AVAILABILITY_URL 'http://127.0.0.1:18181' 'Booking direct availability'
        } elseif ($node.name -like 'ticket-availability-*') {
            Assert-Equal ($launch.Arguments -contains '--ticketing.admission.mode=split') $true 'Availability split flag'
            Assert-Equal ($launch.Arguments -contains '--ticketing.checkout-release.notify-enabled=true') $true 'Availability notifier flag'
        } elseif ($node.name -eq 'payments') {
            Assert-Equal ($launch.Arguments -contains '--payments.approval.mode=inline') $true 'Inline payments flag'
        }
    }

    $base = Join-Path $loadTest 'compose.yaml'
    $overlay = Join-Path $loadTest 'compose.stage3.yaml'
    $default = docker compose -f $base config --format json | ConvertFrom-Json -Depth 30
    $split = docker compose -p ticketing-load-stage3 -f $base -f $overlay config --format json | ConvertFrom-Json -Depth 30
    Assert-Equal $split.name 'ticketing-load-stage3' 'Stage3 Compose project isolation'
    $configTarget = '/etc/prometheus/prometheus.yml'
    $baselineConfig = ($default.services.prometheus.volumes | Where-Object target -EQ $configTarget).source
    $stage3Config = ($split.services.prometheus.volumes | Where-Object target -EQ $configTarget).source
    Assert-Equal (Split-Path $baselineConfig -Leaf) 'prometheus.yml' 'Baseline Prometheus mount'
    Assert-Equal (Split-Path $stage3Config -Leaf) 'prometheus.stage3.yml' 'Stage3 Prometheus mount'
    Assert-Equal ($split.services.prometheus.volumes.Count) ($default.services.prometheus.volumes.Count) 'Prometheus storage mount preserved'
    $defaultText = Get-Content $baselineConfig -Raw
    $stage3Text = Get-Content $stage3Config -Raw
    foreach ($job in [regex]::Matches($defaultText, 'job_name: ([^\r\n]+)')) {
        Assert-Equal ($stage3Text.Contains($job.Value)) $true "Preserved job $($job.Groups[1].Value)"
    }
    foreach ($port in 18185, 18186) {
        Assert-Equal ($stage3Text.Contains("host.docker.internal:$port")) $true "Booking scrape $port"
        Assert-Equal ($defaultText.Contains("host.docker.internal:$port")) $false "Baseline does not scrape booking $port"
    }
    Write-Output 'PASS Stage3 launch configuration and Prometheus overlay'
} finally {
    if (Test-Path -LiteralPath $testOutput) {
        Remove-Item -LiteralPath (Join-Path $testOutput 'processes.json'), (Join-Path $testOutput 'runtime.json') -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath $testOutput
    }
}
