#Requires -Version 7.5
$ErrorActionPreference = 'Stop'
$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$testRoot = Join-Path $tempRoot ('ticketing-stage2-main-' + [guid]::NewGuid().ToString('N'))
$fixture = New-Item -ItemType Directory -Path $testRoot
try {
    $runner = Join-Path $fixture.FullName 'Run.ps1'
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../Run.ps1') -Destination $runner
    New-Item -ItemType Directory -Path "$testRoot/evidence", "$testRoot/stage2", "$testRoot/.work/stage2/apps" | Out-Null
    '[]' | Set-Content -LiteralPath "$testRoot/.work/stage2/apps/processes.json"
    @'
param($OutputDirectory, $StartAt)
'{}' | Set-Content -LiteralPath (Join-Path $OutputDirectory 'screenings.json')
'@ | Set-Content -LiteralPath "$testRoot/evidence/Seed.ps1"
    @'
function Get-Stage2NodeMetrics([string] $cell) { @{ cell = $cell } }
'@ | Set-Content -LiteralPath "$testRoot/stage2/Observe.ps1"

    $launchChecked = @{ value = $false }
    function Start-Sleep($Milliseconds) { }
    function Start-Process($FilePath, $ArgumentList, $WorkingDirectory, $Environment, $WindowStyle,
                           [switch] $PassThru, $RedirectStandardOutput, $RedirectStandardError) {
        $metadata = Get-Content -Raw -LiteralPath (Join-Path $WorkingDirectory 'run.json') | ConvertFrom-Json
        if ($metadata.stage -ne 2 -or $metadata.cell -ne 'D' -or $metadata.mode -ne 'main' -or
            $metadata.lowUsers -ne 2500 -or $metadata.highUsers -ne 5000 -or $metadata.queueVus -ne 20) {
            throw 'Missing Stage2 main evidence metadata'
        }
        if ($Environment.MODE -ne 'main' -or $Environment.LOW_USERS -ne '2500' -or
            $Environment.HIGH_USERS -ne '5000' -or $Environment.QUEUE_VUS -ne '20' -or
            $Environment.STAGE2 -ne 'true' -or $Environment.DIRECT_AVAILABILITY -ne 'false') {
            throw 'Wrong Stage2 main k6 settings'
        }
        $launchChecked.value = $true
        throw 'Stage2 main test intercepted k6 launch'
    }

    $result = try {
        & $runner -Mode main -Stage2Cell D -LowUsers 2500 -HighUsers 5000 -RunId stage2-main-test
    } catch { $_.Exception.Message }
    if (!$launchChecked.value -or $result -notcontains 'Stage2 main test intercepted k6 launch') {
        throw "Stage2 main did not reach the configured k6 launch: $result"
    }
    'Stage2 main k6 launch settings and evidence metadata passed'
} finally {
    $resolved = (Resolve-Path -LiteralPath $fixture.FullName).Path
    if ($resolved -eq $testRoot -and (Split-Path -Parent $resolved) -eq $tempRoot.TrimEnd('\','/')) {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
