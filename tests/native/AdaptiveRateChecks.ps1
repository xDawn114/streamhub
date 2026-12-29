# pwsh -NoProfile -File .\tests\native\AdaptiveRateChecks.ps1 -LinkEngine -Nvenc -Qsv
# -Nvenc uses synthetic textures on a local NVENC 13.1 GPU. The engine is never launched.
# -Qsv encodes synthetic NV12 frames on Intel and decodes the full output locally.
param([switch]$LinkEngine, [switch]$Nvenc, [switch]$Qsv)
$ErrorActionPreference = 'Stop'
$root = 'D:\InPalmDev\work\.tmp\adaptive-rate'
$cache = 'C:/Temp/inpalm-native-candidate-20261211'
$native = (Resolve-Path -LiteralPath "$PSScriptRoot/../../native").Path
$bin = "$cache/msys64/ucrt64/bin"
$clientSource = (Resolve-Path -LiteralPath "$native/../client/artemis-src/app/src/main/jni/moonlight-core/moonlight-common-c").Path
$ff = "$cache/dependencies/ffmpeg/ffmpeg"
$build = "$cache/cmake-build-display-target"
$enet = 'third-party/moonlight-common-c/enet'
$stage = (New-Item -ItemType Directory -Path "$root/run-$(Get-Date -Format yyyyMMdd-HHmmss-fff)-$PID").FullName.Replace('\','/')

function Assert-InputHash($File, $Expected) {
    if ((Get-FileHash -LiteralPath $File).Hash -ne $Expected) { throw "input mismatch $File" }
}

function Apply-CandidatePatch($Name) {
    & git -c core.autocrlf=false apply --no-index --whitespace=nowarn "$native/$Name.patch"
    if ($LASTEXITCODE) { throw "patch failed $Name" }
}

function New-SourceCopy {
    Copy-Item -LiteralPath "$cache/source-baseline/src" -Destination $stage -Recurse
    New-Item -ItemType Directory -Path "$stage/$enet" | Out-Null
    Copy-Item -LiteralPath "$cache/source-baseline/$enet/protocol.c" -Destination "$stage/$enet"
    Assert-InputHash 'src/video.cpp' 'DC06074E559EF69FDAD19444D27646F813F815C928BEF5A1DDC6DBE9403F6714'
    Apply-CandidatePatch 'display-target/display-target'
    $display = Get-Content -LiteralPath "$cache/pinned19/build.json" -Raw | ConvertFrom-Json
    # Only the first_capture_available guard changed since pinned19 (first_frame, not frame_timestamp).
    Assert-InputHash 'src/video.cpp' '74B7EF5BD41262E8D9B93F2DBC57FFFEBA3144A157AE1D422996B46937D5CBA0'
    foreach ($item in $display.changes) {
        if ($item.path -ne 'src/video.cpp') { Assert-InputHash $item.path $item.sha256 }
    }
    foreach ($name in 'control-timeout','control-backoff','control-wait') {
        Apply-CandidatePatch "control-timeout/$name"
    }
    # The 192 control54 stream.cpp remains unchanged in control56.
    Assert-InputHash 'src/stream.cpp' 'E147CD0588E0E2954B0D4D3875C460C1732A64BC56B6C35C3BA3C9F4B9CDF3EC'
    Assert-InputHash "$enet/protocol.c" '819A8A1288BE57696D45DEA19F895D7FB4E99EB6A6E56E894E3F0624D0050D6B'
    Assert-InputHash 'src/input.cpp' '0966FD4249D958C786BC6E0EBA8792E06F6E3DCB353106756F2141207AA3AE65'
    Apply-CandidatePatch 'control-timeout/input-release'
    Assert-InputHash 'src/input.cpp' 'C9036CCCE47E8B897B846DEE62619F5D3A121696C59B9AB3FB6089E428240C75'
    Apply-CandidatePatch 'adaptive-rate/AdaptiveRate'
    Apply-CandidatePatch 'adaptive-rate/AdaptiveRateNvenc'
    & git -c core.autocrlf=false apply --no-index --check --reverse "$native/adaptive-rate/AdaptiveRateNvenc.patch"
    if ($LASTEXITCODE) { throw 'NVENC patch verification' }
    Apply-CandidatePatch 'adaptive-rate/AdaptiveRateQsv'
    & git -c core.autocrlf=false apply --no-index --check --reverse "$native/adaptive-rate/AdaptiveRateQsv.patch"
    if ($LASTEXITCODE) { throw 'QSV patch verification' }
    Apply-CandidatePatch 'first-frame/QsvStartup'
    & git -c core.autocrlf=false apply --no-index --check --reverse "$native/first-frame/QsvStartup.patch"
    if ($LASTEXITCODE) { throw 'QSV startup patch verification' }
    Apply-CandidatePatch 'first-frame/StreamProbe'
    & git -c core.autocrlf=false apply --no-index --check --reverse "$native/first-frame/StreamProbe.patch"
    if ($LASTEXITCODE) { throw 'stream probe patch verification' }
    Apply-CandidatePatch 'control-timeout/rtsp-start'
    Apply-CandidatePatch 'adaptive-rate/FrameOutput'
    & git -c core.autocrlf=false apply --no-index --check --reverse "$native/adaptive-rate/FrameOutput.patch"
    if ($LASTEXITCODE) { throw 'frame output patch verification' }
    foreach ($file in 'src/AdaptiveRate.h','src/stream.cpp','src/video.cpp') {
        if (!(Select-String -LiteralPath $file -SimpleMatch 'AdaptiveRate' -Quiet)) { throw "missing candidate $file" }
    }
}

function Test-ClientBitrateRequest {
    & "$bin/gcc.exe" -O2 -Wall -Wextra "-I$clientSource/src" "-I$clientSource/enet/include" "-I$clientSource/reedsolomon" `
        "$PSScriptRoot/AdaptiveRateSdpChecks.c" -o AdaptiveRateSdpChecks.exe -lws2_32
    if ($LASTEXITCODE) { throw 'SDP generator test compile' }
    & .\AdaptiveRateSdpChecks.exe | Tee-Object -FilePath "$stage/sdp.log"
    if ($LASTEXITCODE) { throw 'unexpected bitrate request in SDP' }
}

function Test-ClientFeedback {
    # Pattern-fill automatic variables to catch any uninitialized bytes in control payloads.
    & "$bin/gcc.exe" -O2 -Wall -fwhole-program -ftrivial-auto-var-init=pattern `
        "-I$clientSource/src" "-I$clientSource/enet/include" "-I$clientSource/enet" "-I$clientSource/reedsolomon" `
        -c "$PSScriptRoot/AdaptiveRateClient.c" -o AdaptiveRateClient.obj
    if ($LASTEXITCODE) { throw 'client feedback test compile' }
    & "$bin/c++.exe" -std=c++20 -O2 -static -Wall -Wextra -I. "-I$ff/include" `
        "$PSScriptRoot/AdaptiveRateWireChecks.cpp" AdaptiveRateClient.obj -o AdaptiveRateWireChecks.exe -lws2_32
    if ($LASTEXITCODE) { throw 'host feedback test compile' }
    & .\AdaptiveRateWireChecks.exe | Tee-Object -FilePath "$stage/wire.log"
    if ($LASTEXITCODE) { throw 'adaptive rate client feedback test' }
}

function Test-StaticEncoder {
    Assert-InputHash "$ff/lib/libavcodec.a" 'B8A5B4846D9E6660CDBDB7F110F39152EE53FFF02840B2275455A64B92B6F742'
    Assert-InputHash "$ff/lib/libx264.a" 'F586B37A38E78404ECB6189B111D904C4B1C37351E87FFAE102D2344C38BD31C'
    $wrap = '-Wl,--wrap=x264_encoder_open_165,--wrap=x264_encoder_close,--wrap=x264_encoder_reconfig,--wrap=x264_encoder_encode'
    & "$bin/c++.exe" -std=c++20 -O2 -static -Wall -Wextra -I. "-I$ff/include" "$PSScriptRoot/AdaptiveRateChecks.cpp" `
        -o AdaptiveRateChecks.exe "-L$ff/lib" $wrap -lavcodec -lavutil -lSvtAv1Enc -lx264 -lx265 -lhdr10plus `
        -lmfplat -lstrmiids -lmfuuid -lvpl -lole32 -luuid -lz -lbcrypt -lws2_32
    if ($LASTEXITCODE) { throw 'archive test compile' }
    foreach ($mode in 'direct','feedback') {
        & .\AdaptiveRateChecks.exe $mode | Tee-Object -FilePath "$stage/$mode.log"
        if ($LASTEXITCODE) { throw "failed $mode" }
    }
}

function Build-NativeObjects {
    $jobs = foreach ($entry in $db) {
        $file = $entry.file.Replace("$cache/source-candidate/", '')
        $name = Split-Path $entry.output -Leaf
        if ($entry.output -match '/nvenc_sdk_(\d+)\.dir/') {
            $name = "$($Matches[1])-$name"
            if (!$LinkEngine -and $name -notmatch '^1301-nvenc_(base|d3d11|d3d11_native|utils)\.cpp\.obj$') { continue }
        } elseif (!$LinkEngine -or $file -notin @('src/input.cpp','src/stream.cpp','src/rtsp.cpp','src/video.cpp',"$enet/protocol.c",
                  'src/platform/windows/display_vram.cpp','src/nvenc/nvenc_dynamic_factory.cpp')) { continue }
        [pscustomobject]@{Command=$entry.command; File=$file; Name=$name}
    }
    if ($Nvenc) {
        # Only the test TU may inspect the native driver table and resource handles.
        $testCommand = ($jobs | Where-Object Name -eq '1301-nvenc_base.cpp.obj').Command
        $jobs += [pscustomobject]@{Command=$testCommand; File="`"$PSScriptRoot/AdaptiveRateNvencChecks.cpp`" -fno-access-control"; Name='AdaptiveRateNvencChecks.obj'}
    }
    $jobs | ForEach-Object -Parallel {
        $compiler, $options = $_.Command.Split(' ',2)
        $flags = ($options -split ' -o ')[0].Replace("$using:cache/source-candidate", "$using:cache/source-baseline")
        $name = $_.Name
        Write-Output "Building $name"
        $info = [Diagnostics.ProcessStartInfo]::new($compiler,"-I$using:stage $flags -o $name -c $($_.File)")
        $info.WorkingDirectory = $using:stage
        $info.UseShellExecute = $false
        $info.CreateNoWindow = $true
        $process = [Diagnostics.Process]::Start($info)
        $process.WaitForExit()
        $code = $process.ExitCode
        $process.Dispose()
        if ($code) { throw $name }
    } -ThrottleLimit 2
    foreach ($job in $jobs) {
        if (!(Test-Path -LiteralPath $job.Name)) { throw "Missing $($job.Name)" }
    }
}

function Test-Decode($Name, $Count) {
    # The engine's static libavcodec has encoders only. Decode the entire elementary stream locally.
    $decoder = (Get-Command ffmpeg.exe -CommandType Application | Select-Object -First 1).Source
    $progress = & $decoder -nostdin -v error -xerror -err_detect explode -threads 4 -f hevc -i "$Name.hevc" `
        -map 0:v -fps_mode passthrough -progress pipe:1 -nostats -f null -
    if ($LASTEXITCODE -or "frame=$Count" -notin $progress -or 'progress=end' -notin $progress) { throw "HEVC decode $Name" }
    "decoded=$Count" | Tee-Object -FilePath "$stage/$Name.log" -Append
}

function Test-Qsv {
    Assert-InputHash "$ff/lib/libavutil.a" '0517A606544F40B82117B8E849E8026764F9F08E56AA45EE7636222FD56FDE6E'
    Assert-InputHash "$bin/../lib/libvpl.a" '56450A6F85E60CFB060083C708ACA0228A83D18DCE207E164D814B1F0464956B'
    $wrap = '-Wl,--wrap=MFXVideoENCODE_Init,--wrap=MFXVideoENCODE_Reset,--wrap=MFXVideoENCODE_Close,--wrap=MFXVideoENCODE_EncodeFrameAsync,--wrap=av_hwdevice_ctx_create_derived,--wrap=MFXLoad,--wrap=MFXUnload,--wrap=MFXVideoCORE_SetHandle'
    & "$bin/c++.exe" -std=c++20 -O2 -static -Wall -Wextra -I. "-I$ff/include" "-I$bin/../include/vpl" `
        "$PSScriptRoot/AdaptiveRateQsvChecks.cpp" -o AdaptiveRateQsvChecks.exe "-L$ff/lib" $wrap `
        -lavcodec -lavutil -lSvtAv1Enc -lx264 -lx265 -lhdr10plus -lmfplat -lstrmiids -lmfuuid `
        -lvpl -lole32 -luuid -lz -lbcrypt -lws2_32 -ld3d11 -ldxgi -ldxguid
    if ($LASTEXITCODE) { throw 'QSV test link' }
    & .\AdaptiveRateQsvChecks.exe startup | Tee-Object -FilePath "$stage/qsv-startup.log"
    if ($LASTEXITCODE) { throw 'QSV startup lifetime' }
    foreach ($mode in 'step','control','rollback','guard','feedback','desktop','low') {
        & .\AdaptiveRateQsvChecks.exe $mode | Tee-Object -FilePath "$stage/qsv-$mode.log"
        if ($LASTEXITCODE) { throw "QSV failed $mode" }
        Test-Decode "qsv-$mode" (@{step=540;control=540;rollback=120;guard=240;feedback=2940;desktop=6000;low=2940}[$mode])
    }
}

function Test-Nvenc {
    $objects = 'base','d3d11','d3d11_native','utils' | ForEach-Object { "1301-nvenc_$_.cpp.obj" }
    $boost = $linkLine.Split(' ') | Where-Object { $_ -like '_deps/boost-build/*' } | ForEach-Object { "$build/$_" }
    & "$bin/c++.exe" -static -o AdaptiveRateNvencChecks.exe AdaptiveRateNvencChecks.obj @objects `
        "$build/CMakeFiles/sunshine.dir/src/stat_trackers.cpp.obj" @boost "-L$ff/lib" `
        -lavutil -ld3d11 -ldxgi -lole32 -luuid -lbcrypt -lws2_32 -ladvapi32
    if ($LASTEXITCODE) { throw 'NVENC test link' }
    foreach ($mode in 'direct','feedback','failure','unsupported','floor','tablet') {
        & .\AdaptiveRateNvencChecks.exe $mode | Tee-Object -FilePath "$stage/nvenc-$mode.log"
        if ($LASTEXITCODE) { throw "NVENC failed $mode" }
        $count = @{direct=540; feedback=2940; failure=120; unsupported=120; floor=120; tablet=540}[$mode]
        Test-Decode "nvenc-$mode" $count
    }
}

function Build-IsolatedEngine {
    Copy-Item -LiteralPath "$build/$enet/libenet.a" -Destination 'libenet.a'
    & "$bin/ar.exe" r libenet.a protocol.c.obj
    if ($LASTEXITCODE) { throw 'enet' }
    Assert-InputHash 'libenet.a' '55ACB546A32FE194964A2EE0E460E19A1F5D430C7B0F62D555AE85445D2B30F9'
    # Remove both original output paths, then resolve all unchanged objects in the read-only cache.
    $link = ($linkLine.Split(' ',2)[1] -split ' -o ')[0].Replace('CMakeFiles/sunshine.dir/src/stream.cpp.obj','stream.cpp.obj')
    $link = $link.Replace('CMakeFiles/sunshine.dir/src/rtsp.cpp.obj','rtsp.cpp.obj')
    $link = $link.Replace('CMakeFiles/sunshine.dir/src/input.cpp.obj','input.cpp.obj')
    $link = $link.Replace("$cache/pinned19/video.cpp.obj",'video.cpp.obj').Replace("$enet/libenet.a",'libenet.a')
    $link = $link.Replace("$cache/pinned19/display_vram.cpp.obj",'display_vram.cpp.obj')
    $link = $link.Replace('CMakeFiles/sunshine.dir/src/nvenc/nvenc_dynamic_factory.cpp.obj','nvenc_dynamic_factory.cpp.obj')
    $link = $link -replace 'CMakeFiles/nvenc_sdk_(\d+)\.dir/src/nvenc/', '$1-'
    $link = $link.Replace('-L/ucrt64/lib',"-L$cache/msys64/ucrt64/lib") -replace '(?<= )(?=CMakeFiles/|_deps/|third-party/)',"$build/"
    $linkArgs = $link -split ' +'
    $sdk = @(Get-ChildItem -Name '*-nvenc_*.obj')
    if ($sdk.Count -ne 24 -or $link.Contains('nvenc_sdk_')) { throw 'NVENC object coverage' }
    foreach ($inputName in $sdk + @('input.cpp.obj','display_vram.cpp.obj','nvenc_dynamic_factory.cpp.obj','stream.cpp.obj','rtsp.cpp.obj','video.cpp.obj','libenet.a')) {
        if ($inputName -notin $linkArgs) { throw "missing $inputName" }
    }
    & "$bin/c++.exe" @linkArgs -o AdaptiveRateCandidate.exe
    if ($LASTEXITCODE) { throw 'engine link' }
    Write-Output 'Engine linked, not launched. ENet archive matches control56.'
}

$saved = $env:TEMP, $env:TMP, $env:TMPDIR, $env:PATH, $env:GIT_CEILING_DIRECTORIES
Push-Location -LiteralPath $stage
try {
    $env:TEMP = $env:TMP = $env:TMPDIR = $stage
    $env:PATH = "$bin;$env:PATH"
    $env:GIT_CEILING_DIRECTORIES = $root
    Write-Output $stage
    New-SourceCopy
    foreach ($test in 'EncoderCacheChecks','StreamProbeChecks','RtspLaunchChecks') {
        & "$bin/c++.exe" -std=c++20 -O2 -static -Wall -Wextra -I. "$PSScriptRoot/$test.cpp" -o "$test.exe"
        if ($LASTEXITCODE) { throw "$test compile" }
        & "./$test.exe" | Tee-Object -FilePath "$stage/$test.log"
        if ($LASTEXITCODE) { throw "$test failed" }
    }
    & "$PSScriptRoot/Run-MouseDisconnectChecks.ps1" -SourceDir "$stage/src" -OutputRoot "$stage/input-test" -Compiler "$bin/c++.exe"
    Test-ClientBitrateRequest
    Test-ClientFeedback
    Test-StaticEncoder
    if ($LinkEngine -or $Nvenc) {
        Assert-InputHash "$build/compile_commands.json" 'D6A5994F056255A15CE852CB3DBEED856B929CA02CBB900109C68BF4813EA629'
        Assert-InputHash "$cache/pinned19/link.command.txt" '5BEA268AAB32F63BB07B96BF4698DF1D92B8EB6E8E154EEE1F77C02061AEF0EE'
        Assert-InputHash "$ff/include/ffnvcodec/nvEncodeAPI.h" '8776FDDCB8FEBC6AEC4D73989B1F21831EB30306BC583DA55B4BF0C14A1DC228'
        $db = Get-Content -LiteralPath "$build/compile_commands.json" -Raw | ConvertFrom-Json
        $linkLine = Get-Content -LiteralPath "$cache/pinned19/link.command.txt" -TotalCount 1
        Build-NativeObjects
    }
    if ($LinkEngine) { Build-IsolatedEngine }
    if ($Nvenc) { Test-Nvenc }
    if ($Qsv) { Test-Qsv }
    $files = @(
        "$native/control-timeout/rtsp-start.patch", 'src/RtspLaunchWindow.h',
        "$PSScriptRoot/RtspLaunchChecks.cpp", 'RtspLaunchChecks.exe', 'RtspLaunchChecks.log',
        "$native/control-timeout/input-release.patch", 'src/input.cpp', 'src/task_pool.h',
        "$PSScriptRoot/Run-MouseDisconnectChecks.ps1", "$PSScriptRoot/MouseDisconnectChecks.cpp",
        'input-test/production_mouse.inc', 'input-test/MouseDisconnectChecks.exe', 'input-test/result.log',
        "$native/first-frame/StreamProbe.patch", 'src/streamhub_probe_cache.h', 'src/streamhub_probe_plan.h',
        "$native/adaptive-rate/FrameOutput.patch", 'src/streamhub_first_frame.h',
        "$PSScriptRoot/EncoderCacheChecks.cpp", 'EncoderCacheChecks.exe', 'EncoderCacheChecks.log',
        "$PSScriptRoot/StreamProbeChecks.cpp", 'StreamProbeChecks.exe', 'StreamProbeChecks.log',
        "$native/first-frame/QsvStartup.patch", 'src/QsvStartup.h', 'src/video.h', 'src/platform/windows/display_vram.cpp',
        "$native/display-target/display-target.patch", "$native/adaptive-rate/AdaptiveRateQsv.patch",
        "$native/adaptive-rate/AdaptiveRate.patch", "$PSScriptRoot/AdaptiveRateChecks.cpp", "$PSScriptRoot/AdaptiveRateReports.h", $PSCommandPath,
        "$PSScriptRoot/AdaptiveRateClient.c", "$PSScriptRoot/AdaptiveRateWireChecks.cpp", 'AdaptiveRateWireChecks.exe', 'wire.log',
        "$clientSource/src/RtspConnection.c", "$clientSource/src/Limelight-internal.h",
        "$clientSource/src/RtpVideoQueue.c", "$clientSource/src/ControlStream.c", "$clientSource/src/ByteBuffer.c", "$clientSource/src/Video.h",
        "$clientSource/src/Platform.c", "$clientSource/src/LinkedBlockingQueue.c", "$clientSource/reedsolomon/rs.c",
        "$clientSource/enet/callbacks.c", "$clientSource/enet/packet.c", "$clientSource/enet/include/enet/enet.h",
        "$PSScriptRoot/AdaptiveRateSdpChecks.c", "$clientSource/src/SdpGenerator.c", "$clientSource/src/Limelight.h",
        'AdaptiveRateSdpChecks.exe', 'sdp.log', "$ff/lib/libavcodec.a", "$ff/lib/libx264.a", 'src/AdaptiveRate.h', 'src/stream.cpp', 'src/stream.h', 'src/rtsp.cpp', 'src/video.cpp',
        "$native/adaptive-rate/AdaptiveRateNvenc.patch", 'src/nvenc/nvenc_base.cpp', 'src/nvenc/nvenc_base.h',
        'src/nvenc/nvenc_encoder.h', 'AdaptiveRateChecks.exe', 'direct.log', 'feedback.log'
    )
    if ($LinkEngine) { $files += 'libenet.a', 'AdaptiveRateCandidate.exe' }
    if ($Nvenc) {
        $files += "$PSScriptRoot/AdaptiveRateNvencChecks.cpp", 'AdaptiveRateNvencChecks.exe', "$ff/include/ffnvcodec/nvEncodeAPI.h"
        $files += Get-ChildItem -Name 'nvenc-*'
    }
    if ($Qsv) {
        $files += "$PSScriptRoot/AdaptiveRateQsvChecks.cpp", 'AdaptiveRateQsvChecks.exe', "$ff/lib/libavutil.a", "$bin/../lib/libvpl.a"
        $files += Get-ChildItem -Name 'qsv-*'
    }
    $files += @(Get-ChildItem -Name '*.obj')
    Get-FileHash -LiteralPath $files | Select-Object Path, Hash | ConvertTo-Json | Set-Content -LiteralPath 'hashes.json'
} finally {
    Pop-Location
    $env:TEMP, $env:TMP, $env:TMPDIR, $env:PATH, $env:GIT_CEILING_DIRECTORIES = $saved
}
