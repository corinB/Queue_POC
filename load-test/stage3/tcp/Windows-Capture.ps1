#Requires -Version 7.5
param(
    [Parameter(Mandatory)][string]$Directory,
    [Parameter(Mandatory)][ValidateRange(30,7200)][int]$TimeoutSeconds
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Capture.ps1"

$journal = Join-Path $Directory 'status.log'
$etl = Join-Path $Directory 'windows.etl'
$capture = Join-Path $Directory 'windows.pcapng'
$stop = Join-Path $Directory 'stop'
$ready = Join-Path $Directory 'ready'
$pktmon = Join-Path $env:windir 'System32/pktmon.exe'
$noSession = '\A\s*(?:Packet Monitor is not running|패킷 모니터가 실행되고 있지 않습니다)\.?\s*\z'
$token = [guid]::NewGuid().ToString('N').Substring(0, 12)
$attempted = [System.Collections.Generic.List[string]]::new()
$failures = [System.Collections.Generic.List[string]]::new()
$attemptedStart = $false

function Write-TraceJournal([string]$Text) {
    Add-Content -LiteralPath $journal -Value ('{0:o} {1}' -f [DateTimeOffset]::UtcNow, $Text) -Encoding utf8
}

function Convert-PacketMonitorText([byte[]]$Bytes) {
    if ($Bytes.Length -ge 2 -and $Bytes[0] -eq 255 -and $Bytes[1] -eq 254) {
        return [Text.Encoding]::Unicode.GetString($Bytes, 2, $Bytes.Length - 2)
    }
    try { return [Text.UTF8Encoding]::new($false, $true).GetString($Bytes) }
    catch [Text.DecoderFallbackException] {
        [Text.Encoding]::RegisterProvider([Text.CodePagesEncodingProvider]::Instance)
        return [Text.Encoding]::GetEncoding([Globalization.CultureInfo]::CurrentCulture.TextInfo.OEMCodePage).GetString($Bytes)
    }
}

function Invoke-OwnedPacketMonitor([string[]]$Arguments) {
    $info = [Diagnostics.ProcessStartInfo]::new($pktmon)
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($argument in $Arguments) { $info.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::Start($info)
    $stdout = [IO.MemoryStream]::new()
    $stderr = [IO.MemoryStream]::new()
    try {
        $out = $process.StandardOutput.BaseStream.CopyToAsync($stdout)
        $err = $process.StandardError.BaseStream.CopyToAsync($stderr)
        $process.WaitForExit()
        [void]$out.GetAwaiter().GetResult()
        [void]$err.GetAwaiter().GetResult()
        $code = $process.ExitCode
        $message = ((Convert-PacketMonitorText ($stdout.ToArray())) + "`n" +
            (Convert-PacketMonitorText ($stderr.ToArray()))).Trim().TrimStart([char]0xFEFF)
    } finally {
        $stdout.Dispose()
        $stderr.Dispose()
        $process.Dispose()
    }
    Write-TraceJournal ("pktmon {0} -> {1}`n{2}" -f ($Arguments -join ' '), $code, $message)
    if ($code -ne 0) { throw "pktmon $($Arguments[0]) exited $code; see $journal" }
    return $message
}

try {
    Assert-Stage3TraceAdministrator
    if ((Invoke-OwnedPacketMonitor @('status')) -notmatch $noSession) { throw 'A pktmon session is already active or its status was not recognized' }
    if (!(Test-Stage3PacketFilters (Invoke-OwnedPacketMonitor @('filter','list')) @())) { throw 'Found existing pktmon filters or could not verify an empty inventory' }
    foreach ($port in 18180,18181,18182,18185,18186) {
        foreach ($flag in 'SYN','RST') {
            if (!(Test-Stage3PacketFilters (Invoke-OwnedPacketMonitor @('filter','list')) $attempted.ToArray())) {
                throw 'Pktmon filter inventory changed during setup'
            }
            $name = "tcp-$token-$port-$flag"
            $attempted.Add($name)
            [void](Invoke-OwnedPacketMonitor @('filter','add',$name,'-d','IPv4','-t','TCP',$flag,'-p',[string]$port))
        }
    }
    if (!(Test-Stage3PacketFilters (Invoke-OwnedPacketMonitor @('filter','list')) $attempted.ToArray()) -or
            (Invoke-OwnedPacketMonitor @('status')) -notmatch $noSession) { throw 'Pktmon ownership changed before start' }
    # Loopback forwarding can be absent from packet blocks. Retain TCP and socket event metadata too.
    $attemptedStart = $true
    [void](Invoke-OwnedPacketMonitor @('start','--capture','--comp','all','--pkt-size','54','--trace',
        '--provider','Microsoft-Windows-TCPIP','--keywords','0x1040040048f','--level','5',
        '--provider','Microsoft-Windows-Winsock-AFD','--keywords','0xE','--level','4',
        '--file-name',$etl,'--file-size','512','--log-mode','circular'))
    if (!(Invoke-OwnedPacketMonitor @('status')).Contains($etl, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Pktmon did not report the expected trace file'
    }
    [IO.File]::WriteAllText($ready, [DateTimeOffset]::UtcNow.ToString('o'))
    $elapsed = [Diagnostics.Stopwatch]::StartNew()
    while (!(Test-Path -LiteralPath $stop) -and $elapsed.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        Start-Sleep -Milliseconds 200
    }
    if (!(Test-Path -LiteralPath $stop)) { Write-TraceJournal 'Capture reached its timeout' }
} catch {
    $failures.Add($_.ToString())
    Write-TraceJournal "Capture failure: $_"
} finally {
    if ($attempted.Count) {
        try {
            $status = Invoke-OwnedPacketMonitor @('status')
            if ($status -notmatch $noSession) {
                if (!$attemptedStart -or !$status.Contains($etl, [StringComparison]::OrdinalIgnoreCase)) {
                    throw 'A different or unidentified pktmon session is active; it was left untouched'
                }
                [void](Invoke-OwnedPacketMonitor @('stop'))
            }
            $actual = Get-Stage3PacketFilterNames (Invoke-OwnedPacketMonitor @('filter','list'))
            if ($null -eq $actual -or @($actual | Where-Object { $_ -cnotin $attempted }).Count) {
                throw 'Pktmon filter ownership cannot be confirmed; filters were left untouched'
            }
            if ($actual.Count) { [void](Invoke-OwnedPacketMonitor @('filter','remove')) }
        } catch {
            $failures.Add($_.ToString())
            Write-TraceJournal "Cleanup failure: $_"
        }
    }
}
if ($attemptedStart -and (Test-Path -LiteralPath $etl)) {
    try { [void](Invoke-OwnedPacketMonitor @('etl2pcap',$etl,'--out',$capture)) }
    catch { $failures.Add($_.ToString()); Write-TraceJournal "Conversion failure: $_" }
} elseif (!$failures.Count) {
    $failures.Add('Expected ETL file was not created')
}
if ($failures.Count) { throw ($failures -join ' ') }
Write-TraceJournal 'Capture and conversion complete'
