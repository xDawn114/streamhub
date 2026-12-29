#Requires -Version 7
param([Parameter(Mandatory)][string]$ArtifactRoot)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force -Path $ArtifactRoot | Out-Null
$taskLog = Join-Path $ArtifactRoot 'fixture.log'
$taskOutput = Join-Path $ArtifactRoot 'parsed.json'
$taskPhases = @('session-start','video-wait-begin','video-ping-ready','capture-begin','encode-device-begin','encode-device-ready','encoder-begin','encoder-ready','initial-idr-queued','idr-requested','encode-submit','first-idr-encoded','first-idr-dequeued','first-idr-send-begin','first-idr-send-complete')
$taskLines = for ($taskN = 0; $taskN -lt $taskPhases.Count; $taskN++) {
    "[StreamHubFrame] session=1 origin_us=100000 phase=$($taskPhases[$taskN]) elapsed_ms=$($taskN*10) frame=1"
}
$taskLegacy = $taskLines
$taskLines += '[StreamHubFrame] session=1 origin_us=200000 phase=session-start elapsed_ms=0 frame=0'
$taskLines += '[StreamHubFrame] session=2 origin_us=300000 phase=session-start elapsed_ms=0 frame=0'
$taskLines += '[StreamHubFrame] session=2 origin_us=300000 phase=session-start elapsed_ms=1 frame=0'
$taskLines += $taskLegacy | ForEach-Object { $_.Replace('session=1 origin_us=100000', 'session=3 origin_us=400000').Replace('phase=encoder-ready elapsed_ms=70', 'phase=encoder-ready elapsed_ms=1') }
$taskLines += $taskLegacy | ForEach-Object { $_.Replace('session=1 origin_us=100000', 'session=4 origin_us=500000').Replace('phase=first-idr-send-complete elapsed_ms=140 frame=1', 'phase=first-idr-send-complete elapsed_ms=140 frame=2') }
$taskLines += $taskLegacy | ForEach-Object { $_.Replace('session=1 ', 'session=5 ').Replace('phase=encode-submit elapsed_ms=100', 'phase=encode-submit elapsed_ms=69') }
$taskCases = @(
    @{ capture=96;  readyToCapture=26;    captureToSubmit=4 }
    @{ capture=96;  readyToCapture=$null; captureToSubmit=4;     missing='encoder-ready' }
    @{ capture=96;  readyToCapture=26;    captureToSubmit=$null; missing='encode-submit' }
    @{ capture=96;  readyToCapture=$null; captureToSubmit=$null; duplicate='first-capture-available' }
    @{ capture=96;  readyToCapture=$null; captureToSubmit=4;     duplicate='encoder-ready' }
    @{ capture=96;  readyToCapture=26;    captureToSubmit=$null; duplicate='encode-submit' }
    @{ capture=69;  readyToCapture=$null; captureToSubmit=31;    reversed=$true }
    @{ capture=101; readyToCapture=31;    captureToSubmit=$null; reversed=$true }
    @{ capture=100; readyToCapture=30;    captureToSubmit=0 }
)
$taskId = 6
foreach ($taskCase in $taskCases) {
    $taskCapture = "[StreamHubFrame] session=1 origin_us=100000 phase=first-capture-available elapsed_ms=$($taskCase.capture) frame=1"
    foreach ($taskLine in ($taskLegacy + $taskCapture)) {
        if ($taskCase.missing -and $taskLine.Contains("phase=$($taskCase.missing) ")) { continue }
        $taskSample = $taskLine.Replace('session=1 ', "session=$taskId ")
        $taskLines += $taskSample
        if ($taskCase.duplicate -and $taskLine.Contains("phase=$($taskCase.duplicate) ")) { $taskLines += $taskSample }
    }
    $taskId++
}
$taskLines | Set-Content -LiteralPath $taskLog -Encoding utf8
& (Join-Path $PSScriptRoot '../../scripts/Measure-FirstFrameNativeTrace.ps1') -LogPath $taskLog -OutputPath $taskOutput
$taskResult = Get-Content -LiteralPath $taskOutput -Raw | ConvertFrom-Json
if ($taskResult.sessions.Count -ne (6 + $taskCases.Count)) { throw 'Session/process restarts were merged.' }
if (-not $taskResult.sessions[0].complete -or $taskResult.sessions[0].encoderInitMs -ne 10 -or $taskResult.sessions[0].sessionToSendMs -ne 140) { throw 'Complete stage timing differs.' }
if ($taskResult.sessions[1].complete -or $null -ne $taskResult.sessions[1].sessionToSendMs -or $null -ne $taskResult.sessions[1].firstEncodedFrame) { throw 'Missing data was promoted to a timing.' }
if (-not $taskResult.sessions[2].duplicateStages -or $taskResult.sessions[2].complete) { throw 'Duplicate stages were accepted.' }
if ($taskResult.sessions[3].complete -or $taskResult.sessions[3].orderedStages -or $null -ne $taskResult.sessions[3].encoderInitMs) { throw 'Negative stage interval was accepted.' }
if ($taskResult.sessions[4].complete -or $taskResult.sessions[4].sameIdrFrame) { throw 'Different recovery IDRs were merged into a first-frame measurement.' }
if ($taskResult.sessions[5].complete -or $taskResult.sessions[5].orderedStages) { throw 'Legacy ready-to-submit order was not checked.' }
$taskOld = $taskResult.sessions[0]
if ($taskOld.missingStages.Count -ne 0 -or $taskOld.PSObject.Properties.Name -notcontains 'encoderReadyToFirstCaptureMs' -or
    $taskOld.PSObject.Properties.Name -notcontains 'firstCaptureToEncodeSubmitMs' -or $null -ne $taskOld.encoderReadyToFirstCaptureMs -or
    $null -ne $taskOld.firstCaptureToEncodeSubmitMs) { throw 'Legacy traces must keep both optional capture intervals explicitly null.' }
$taskId = 6
foreach ($taskCase in $taskCases) {
    $taskSession = $taskResult.sessions[$taskId]
    if ($taskSession.encoderReadyToFirstCaptureMs -ne $taskCase.readyToCapture -or $taskSession.firstCaptureToEncodeSubmitMs -ne $taskCase.captureToSubmit) {
        throw "Incorrect ready-to-capture or capture-to-submit interval for session $taskId."
    }
    if ($taskSession.complete -ne (-not ($taskCase.missing -or $taskCase.duplicate -or $taskCase.reversed)) -or
        $taskSession.duplicateStages -ne [bool]$taskCase.duplicate -or $taskSession.orderedStages -ne (-not $taskCase.reversed)) {
        throw "Incorrect capture stage validation for session $taskId."
    }
    $taskId++
}
Write-Output "PASS: $($taskResult.sessions.Count) trace sessions cover optional capture timing, missing and duplicate endpoints, time order, measured zero, restarts and mismatched IDRs."
