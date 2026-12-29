param(
    [Parameter(Mandatory)][string]$Build,
    [Parameter(Mandatory)][string]$Output,
    [ValidateRange(2,12)][int]$Rounds=4,
    [ValidateRange(60,600)][int]$Frames=180,
    [scriptblock]$CheckIdle
)
$ErrorActionPreference='Stop'
$buildPath=(Resolve-Path -LiteralPath $Build).Path
$dir=(New-Item -ItemType Directory -Path $Output -ErrorAction Stop).FullName
$meta=Get-Content -LiteralPath (Join-Path $buildPath 'build-encode.json') -Raw | ConvertFrom-Json
function Check-Hash([string]$File,[string]$Expected) {
    $actual=(Get-FileHash -LiteralPath (Join-Path $buildPath $File) -Algorithm SHA256).Hash
    if ($actual -cne $Expected) { throw "hash mismatch: $File" }
}
Check-Hash 'zlib1.dll' $meta.zlib
foreach ($ver in 'pinned10','pinned11') { Check-Hash "$ver-encode.exe" $meta.$ver.exe }
Copy-Item -LiteralPath (Join-Path $buildPath 'build-encode.json') -Destination $dir
$os=Get-CimInstance Win32_OperatingSystem
if ($os.FreePhysicalMemory -lt 512KB) { throw 'Less than 512 MiB available' }
$machine=[ordered]@{os=$os.Caption; build=$os.BuildNumber; logical=[Environment]::ProcessorCount; freeMiB=[int]($os.FreePhysicalMemory/1024); rounds=$Rounds; frames=$Frames; startedUtc=[DateTime]::UtcNow.ToString('o')}
$machine | ConvertTo-Json | Set-Content -LiteralPath "$dir\machine.json" -Encoding UTF8
foreach ($mode in 'verify','serial','paced') {
    $runs=if ($mode -eq 'verify') { 1 } else { $Rounds }
    $n=if ($mode -eq 'verify') { 44 } else { $Frames }
    for ($r=1;$r -le $runs;++$r) {
        if ($CheckIdle) { & $CheckIdle | ConvertTo-Json -Depth 5 -Compress | Add-Content "$dir\idle.jsonl" -Encoding UTF8 }
        $versions=if ($r % 2) { 'pinned10','pinned11' } else { 'pinned11','pinned10' }
        foreach ($ver in $versions) {
            $prefix=Join-Path $dir "$mode-$r-$ver"
            $exe=Join-Path $buildPath "$ver-encode.exe"
            $start=New-Object System.Diagnostics.ProcessStartInfo
            $start.FileName=$exe
            $start.Arguments=('{0} {1} "{2}"' -f $mode,$n,$prefix)
            $start.WorkingDirectory=$dir
            $start.UseShellExecute=$false
            $start.CreateNoWindow=$true
            $start.RedirectStandardError=$true
            $proc=[Diagnostics.Process]::Start($start)
            $err=$proc.StandardError.ReadToEndAsync()
            if (!$proc.WaitForExit(60000)) { $proc.Kill(); throw "timed out: $prefix" }
            $err.GetAwaiter().GetResult() | Set-Content -LiteralPath "$prefix.stderr" -Encoding UTF8
            if ($proc.ExitCode -ne 0) { throw "failed ($($proc.ExitCode)): $prefix" }
            $entry=[ordered]@{label="$mode-$r-$ver"; utc=[datetime]::UtcNow.ToString('o'); code=$proc.ExitCode; raw=[IO.File]::ReadAllText("$prefix.txt").Trim(); stream=(Get-FileHash -LiteralPath "$prefix.h264").Hash}
            $proc.Dispose()
            $entry | ConvertTo-Json -Compress | Add-Content -LiteralPath "$dir\runs.jsonl" -Encoding UTF8
            Write-Output "$mode-$r-$ver $($entry.raw)"
        }
    }
}
if ($CheckIdle) { & $CheckIdle | ConvertTo-Json -Depth 5 -Compress | Add-Content "$dir\idle.jsonl" -Encoding UTF8 }
