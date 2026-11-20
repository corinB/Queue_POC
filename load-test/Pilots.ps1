#Requires -Version 7.5
param(
    [ValidatePattern('^[a-zA-Z0-9_-]{1,53}$')][string] $RunPrefix = "stage1-pilots-$([DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ'))",
    [ValidateRange(0, 600)][int] $WarmupSeconds = 30
)

$ErrorActionPreference = 'Stop'
$output = Join-Path $PSScriptRoot '.work/runs'
$passed = @()
$findings = @()
foreach ($level in 1000, 2500, 5000, 7500, 10000) {
    $id = "$RunPrefix-$level"
    $directory = Join-Path $output $id
    & (Join-Path $PSScriptRoot 'Run.ps1') -Mode pilot -RunId $id -QueueUsers $level -WarmupSeconds $WarmupSeconds
    $result = & (Join-Path $PSScriptRoot 'Assess.ps1') -SummaryPath (Join-Path $directory 'summary.json') -PassedLevels $passed
    $result | Set-Content -LiteralPath (Join-Path $directory 'assessment.json') -Encoding utf8
    $finding = $result | ConvertFrom-Json
    $findings += $finding
    if ($finding.passed) { $passed += $level }
    [ordered]@{ levels = $findings; selected = @($finding.selected) } | ConvertTo-Json -Depth 8 |
        Set-Content -LiteralPath (Join-Path $output "$RunPrefix.json") -Encoding utf8
    Write-Output $result
    if (!$finding.passed) { break }
}
