param([switch] $Offline, [switch] $Stage2, [switch] $Stage3)

$ErrorActionPreference = 'Stop'
if ($Stage2 -and $Stage3) { throw 'Choose either Stage2 or Stage3.' }
$root = Split-Path $PSScriptRoot -Parent
$wrapper = Join-Path $root 'ticket-availability/gradlew.bat'
$init = Join-Path $PSScriptRoot 'metrics.init.gradle'
$builds = Join-Path $PSScriptRoot $(if ($Stage3) { '.work/stage3/build' } elseif ($Stage2) { '.work/stage2/build' } else { '.work/build' })
$modules = @('ticket-availability', 'payments', 'fake-pg')
if ($Stage3) { $modules += 'booking' }
$jars = foreach ($module in $modules) {
    $destination = Join-Path $builds $module
    $arguments = @('-p', (Join-Path $root $module), '--init-script', $init, "-PloadBuildDir=$destination",
        '--project-cache-dir', (Join-Path $destination 'cache'), '--console=plain', 'bootJar')
    if ($Offline) { $arguments += '--offline' }
    & $wrapper @arguments | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "$module bootJar failed ($LASTEXITCODE)" }
    $archives = @(Get-ChildItem -LiteralPath (Join-Path $destination 'libs') -Filter '*.jar')
    if ($archives.Count -ne 1) { throw "Expected one $module executable JAR" }
    $archives[0].FullName
}
& (Join-Path $PSScriptRoot 'checks/jars.ps1') -Jars $jars
Get-FileHash -Algorithm SHA256 -LiteralPath $jars
