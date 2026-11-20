function Replace-RunnerSource([string] $Source, [string] $Before, [string] $After, [int] $Expected = 1) {
    $count = [regex]::Matches($Source, [regex]::Escape($Before)).Count
    if ($count -ne $Expected) { throw "Runner source anchor expected $Expected matches, found ${count}: $Before" }
    $Source.Replace($Before, $After)
}

function New-RunnerFiles {
    $scriptDirectory = Join-Path $driver 'script'
    $evidenceDirectory = Join-Path $driver 'evidence'
    New-Item -ItemType Directory -Force -Path $scriptDirectory, $evidenceDirectory | Out-Null

    $workload = [IO.File]::ReadAllText((Join-Path $loadTestRoot 'k6/stage1.js'))
    $targets = ConvertTo-Json -InputObject @($BaseUrl, $pgUrl, $opsUrl) -Compress
    $workload = Replace-RunnerSource $workload 'function localUrl(value) {' @"
const stage3K3s = stage3 && __ENV.STAGE3_K3S === 'true';
const k3sTargets = new Set($targets);
function localUrl(value) {
    if (stage3K3s && k3sTargets.has(value)) return value;
"@
    $workload = Replace-RunnerSource $workload 'const destinationPort = Number(/^http:\/\/127\.0\.0\.1:(\d+)(?:\/|$)/.exec(req.url)?.[1]);' @'
const destination = /^http:\/\/([a-z0-9.-]+)(?::(\d+))?(?:\/|$)/.exec(req.url);
    const destinationPort = Number(destination?.[2] ?? 80);
    if (stage3K3s) return {phase, journey, route, method: req.method, destinationHost: destination?.[1], destinationPort};
'@
    [IO.File]::WriteAllText((Join-Path $scriptDirectory 'stage1.js'), $workload)
    Copy-Item -LiteralPath (Join-Path $loadTestRoot 'k6/schedule.mjs') -Destination $scriptDirectory

    foreach ($name in $evidenceFiles) {
        $source = [IO.File]::ReadAllText((Join-Path $loadTestRoot "evidence/$name"))
        switch ($name) {
            'Common.ps1' {
                $functionOffset = $source.IndexOf('function Get-LoadSql(')
                if ($functionOffset -lt 0) { throw 'The evidence SQL reader is missing.' }
                $source = $source.Substring($functionOffset)
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T postgres' '& $kubectl @kubeArgs exec -i deploy/postgres --'
            }
            'Seed.ps1' {
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T kafka' '& $kubectl @kubeArgs exec -i deploy/kafka --'
                $source = Replace-RunnerSource $source 'kafka:19092' 'kafka:9092'
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T redis' '& $kubectl @kubeArgs exec deploy/redis --'
            }
            'Collect.ps1' {
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T redis' '& $kubectl @kubeArgs exec deploy/redis --'
            }
            'Split.ps1' {
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T redis redis-cli --raw --scan' '& $kubectl @kubeArgs exec deploy/redis -- redis-cli --raw --scan'
                $source = Replace-RunnerSource $source 'docker @ComposeArgs exec -T redis redis-cli --raw)' '& $kubectl @kubeArgs exec -i deploy/redis -- redis-cli --raw)'
            }
        }
        [IO.File]::WriteAllText((Join-Path $evidenceDirectory $name), $source)
    }

    $capture = [IO.File]::ReadAllText((Join-Path $loadTestRoot 'Capture.ps1'))
    $capture = Replace-RunnerSource $capture '$PSScriptRoot' '$loadTestRoot' 3
    $capture = Replace-RunnerSource $capture "'http://127.0.0.1:19090'" '$prometheusBase'
    $capture = Replace-RunnerSource $capture '$visualUrl = "http://127.0.0.1:13000/d/$($dashboard.uid)?from=$([long]($from * 1000))&to=$([long]($to * 1000))&var-run_id=$RunId"' '$visualUrl = $null'
    $capture = Replace-RunnerSource $capture 'Write-Output "Grafana: $visualUrl"' ''
    [IO.File]::WriteAllText((Join-Path $driver 'Capture.K3s.ps1'), $capture)

    foreach ($scriptPath in @((Join-Path $driver 'Capture.K3s.ps1')) +
        @($evidenceFiles | Where-Object { $_.EndsWith('.ps1') } | ForEach-Object { Join-Path $evidenceDirectory $_ })) {
        $tokens = $errors = $null
        [void][System.Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$tokens, [ref]$errors)
        if ($errors) { throw "Generated script $scriptPath has parse errors: $($errors -join ', ')" }
    }
}
