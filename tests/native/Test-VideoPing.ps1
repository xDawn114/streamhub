param([Parameter(Mandatory)][string]$OutputRoot)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a fresh evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = (Resolve-Path (Join-Path $PSScriptRoot '..\..\client\artemis-src\app\src\main\jni\moonlight-core\moonlight-common-c')).Path
$test = Join-Path $PSScriptRoot 'VideoPingChecks.c'
$output = Join-Path $run 'video-ping-checks.exe'
# LTO drops the unused receiver and codec functions included with the real ping thread.
& gcc -std=c11 -O2 -flto -fno-strict-aliasing -ffunction-sections -fdata-sections -D_WIN32_WINNT=0x0A00 @(
    '-I', "$source\src", '-I', "$source\enet\include", '-I', "$source\reedsolomon",
    '-I', "$(Split-Path $source)\openssl\include", $test, '-Wl,--gc-sections', '-lws2_32', '-o', $output
)
if ($LASTEXITCODE) { throw 'Could not build the MinGW video ping check.' }
& $output | Tee-Object (Join-Path $run 'result.txt')
if ($LASTEXITCODE) { throw 'Video ping check failed.' }
Get-FileHash -LiteralPath @("$source\src\VideoStream.c", $test, $output, $PSCommandPath) |
    ConvertTo-Json | Set-Content (Join-Path $run 'hashes.json')
