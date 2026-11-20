param([Parameter(Mandatory)][string[]] $Jars)

$ErrorActionPreference = 'Stop'
foreach ($jar in $Jars) {
    $archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $jar).Path)
    try {
        $registry = @($archive.Entries | Where-Object FullName -Like 'BOOT-INF/lib/micrometer-registry-prometheus-*.jar')
        if ($registry.Count -ne 1) {
            throw "Expected one Prometheus registry in $jar, found $($registry.Count)"
        }
    } finally {
        $archive.Dispose()
    }
}
