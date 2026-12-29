param(
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$Ndk = 'C:\Android\Sdk\ndk\27.0.12077973'
)
$ErrorActionPreference='Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a fresh evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = (Resolve-Path (Join-Path $PSScriptRoot '..\..\client\artemis-src\app\src\main\jni\moonlight-core\moonlight-common-c')).Path
$inputFile = Join-Path $source 'src\InputStream.c'
$files = 'callbacks','compress','host','list','packet','peer','protocol','unix' | ForEach-Object { Join-Path $source "enet\$_.c" }
$files += "$source\src\LinkedBlockingQueue.c", "$source\src\Platform.c"
$compiler = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$output = Join-Path $run 'touch-checks'
& $compiler --target=aarch64-linux-android26 -O2 -DHAS_SOCKLEN_T=1 -DLC_ANDROID -DHAVE_CLOCK_GETTIME=1 `
    -I "$source\enet\include" -I "$source\src" -I "$source\reedsolomon" '-Wl,-z,max-page-size=16384' `
    -ffunction-sections -fdata-sections '-Wl,--gc-sections' `
    (Join-Path $PSScriptRoot 'TouchStreamChecks.c') @files -o $output
if ($LASTEXITCODE) { throw 'Could not build Android ENet checks.' }
Get-FileHash -LiteralPath (@($inputFile, $output, (Join-Path $PSScriptRoot 'TouchStreamChecks.c'), "$source\enet\include\enet\enet.h") + $files) | ConvertTo-Json | Set-Content (Join-Path $run 'hashes.json')
Write-Output "ARM64 Android loopback check: $output"
