$loadComposeProject = $env:TICKETING_LOAD_COMPOSE_PROJECT
if (!$loadComposeProject) { $loadComposeProject = if ($Stage3) { 'ticketing-load-stage3' } else { 'ticketing-load' } }
if ($loadComposeProject -cnotmatch '^[a-z0-9][a-z0-9_-]*$') {
    throw 'Invalid load-test Compose project name'
}
$ComposeArgs = @('compose', '-p', $loadComposeProject, '-f', (Join-Path $PSScriptRoot '../compose.yaml'))

function Get-LoadSql([string]$database, [string]$query) {
    $lines = $query | docker @ComposeArgs exec -T postgres psql -X -U postgres -d $database -qAt -v ON_ERROR_STOP=1
    if ($LASTEXITCODE -ne 0) { throw "PostgreSQL evidence failed for $database" }
    $lines | ConvertFrom-Json -AsHashtable -DateKind String -NoEnumerate
}

function Save-EvidenceJson([string]$path, $data) {
    $data | ConvertTo-Json -Depth 40 | Set-Content -LiteralPath $path -Encoding utf8
}
