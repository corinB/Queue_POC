[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$loadTest = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$stage3 = Join-Path $loadTest '.work/stage3'
$imageWork = Join-Path $stage3 'k3s'
$imageContext = Join-Path $imageWork 'image-context'
$imageTag = 'ticketing-k3s-stage3:20261210'
$baseImage = 'eclipse-temurin:21.0.10_7-jre-alpine'
$applications = @('booking', 'fake-pg', 'payments', 'ticket-availability')
$archives = [ordered]@{}

foreach ($application in $applications) {
    $libs = Join-Path $stage3 "build/$application/libs"
    $jars = @(Get-ChildItem -LiteralPath $libs -Filter '*.jar' -File -ErrorAction SilentlyContinue)
    if ($jars.Count -ne 1) { throw "Expected one existing $application Stage 3 executable JAR in $libs" }
    $archives[$application] = $jars[0].FullName
}
& (Join-Path $loadTest 'checks/jars.ps1') -Jars @($archives.Values)

$baseId = & docker image inspect --format '{{.Id}}' $baseImage
if ($LASTEXITCODE -ne 0 -or $baseId -cnotmatch '^sha256:[0-9a-f]{64}$') {
    throw "Required local image is unavailable: $baseImage"
}

New-Item -Path $imageContext -ItemType Directory -Force | Out-Null
$jarHashes = [ordered]@{}
foreach ($application in $applications) {
    $source = $archives[$application]
    $target = Join-Path $imageContext "$application.jar"
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $source).Hash
    Copy-Item -LiteralPath $source -Destination $target -Force
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $target).Hash -cne $hash) {
        throw "Copied JAR hash differs for $application"
    }
    $jarHashes[$application] = $hash
}

$dockerfile = Join-Path $PSScriptRoot 'Dockerfile'
& docker build --pull=false --network=none --file $dockerfile --tag $imageTag $imageContext | Out-Host
if ($LASTEXITCODE -ne 0) { throw "App image build failed ($LASTEXITCODE)" }

$imageId = & docker image inspect --format '{{.Id}}' $imageTag
if ($LASTEXITCODE -ne 0 -or $imageId -cnotmatch '^sha256:[0-9a-f]{64}$') {
    throw "Built image is unavailable: $imageTag"
}
$evidence = [ordered]@{
    image = $imageTag
    imageId = $imageId
    baseImage = $baseImage
    baseImageId = $baseId
    jarSha256 = $jarHashes
}
$evidenceJson = $evidence | ConvertTo-Json -Depth 4
$evidenceJson | Set-Content -LiteralPath (Join-Path $imageWork 'images.json') -Encoding utf8NoBOM
Write-Output $evidenceJson
