param(
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$Ndk = 'C:\Android\Sdk\ndk\27.0.12077973'
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a fresh evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = (Resolve-Path (Join-Path $PSScriptRoot '..\..\client\artemis-src\app\src\main\jni\moonlight-core\moonlight-common-c')).Path
$crypto = Join-Path (Split-Path $source) 'openssl'
$files = 'callbacks','compress','host','list','packet','peer','protocol','unix' | ForEach-Object { Join-Path $source "enet\$_.c" }
$files += 'Platform','PlatformSockets','PlatformCrypto','LinkedBlockingQueue','ByteBuffer','Misc' | ForEach-Object { Join-Path $source "src\$_.c" }
$files += "$crypto\arm64-v8a\libcrypto.a"
$test = Join-Path $PSScriptRoot 'ControlDisconnectChecks.c'
$compiler = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$output = Join-Path $run 'control-cause'
& $compiler --target=aarch64-linux-android26 -O2 -DHAS_SOCKLEN_T=1 -DLC_ANDROID -DHAVE_CLOCK_GETTIME=1 `
    -I "$source\enet\include" -I "$source\src" -I "$source\reedsolomon" -I "$crypto\include" `
    -ffunction-sections -fdata-sections '-Wl,--gc-sections' '-Wl,-z,max-page-size=16384' `
    $test @files -o $output
if ($LASTEXITCODE) { throw 'Could not build Android control disconnect checks.' }
Get-FileHash -LiteralPath (@("$source\src\ControlStream.c", "$source\enet\include\enet\enet.h", $output, $test, $PSCommandPath) + $files) |
    ConvertTo-Json | Set-Content (Join-Path $run 'hashes.json')
Write-Output "ARM64 Android loopback check: $output <timeout|queue|now|queuedNow|reliable|once|healthy|recover|local|bounds|wait|serviceWait|brief|blackout|feedback|feedbackFull|feedbackFixed|feedbackLegacy|feedbackV1>"
