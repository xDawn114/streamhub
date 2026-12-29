param(
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$Ndk = 'C:\Android\Sdk\ndk\27.0.12077973'
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a fresh evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = (Resolve-Path (Join-Path $PSScriptRoot '..\..\client\artemis-src\app\src\main\jni\moonlight-core\moonlight-common-c')).Path
$crypto = Join-Path (Split-Path $source) 'openssl'
$files = 'Platform','PlatformSockets','PlatformCrypto','RtpVideoQueue','VideoDepacketizer','LinkedBlockingQueue','ByteBuffer','Misc' |
    ForEach-Object { Join-Path $source "src\$_.c" }
$files += "$source\reedsolomon\rs.c", "$crypto\arm64-v8a\libcrypto.a"
$test = Join-Path $PSScriptRoot 'VideoStartChecks.c'
$compiler = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$output = Join-Path $run 'video-start-checks'
& $compiler --target=aarch64-linux-android26 -O2 -DHAS_SOCKLEN_T=1 -DLC_ANDROID -DHAVE_CLOCK_GETTIME=1 `
    -I "$source\enet\include" -I "$source\src" -I "$source\reedsolomon" -I "$crypto\include" `
    -ffunction-sections -fdata-sections '-Wl,--gc-sections' '-Wl,-z,max-page-size=16384' `
    $test @files -o $output
if ($LASTEXITCODE) { throw 'Could not build Android video startup checks.' }
Get-FileHash -LiteralPath (@("$source\src\VideoStream.c", $output, $test, $PSCommandPath) + $files) |
    ConvertTo-Json | Set-Content (Join-Path $run 'hashes.json')
Write-Output "ARM64 Android loopback check: $output <empty|partial|repeat|full|late|stop|delayed|reconnect> <plain|encrypted>"
