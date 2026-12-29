param(
    [Parameter(Mandatory)][string]$SourcePath,
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$Compiler = 'g++'
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a new evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = Get-Content -LiteralPath $SourcePath -Raw
function Export-Block([string]$file, [string]$pattern, [string]$source = $script:source) {
    $match = [regex]::Match($source, $pattern)
    if (!$match.Success) { throw "Missing production block: $file" }
    $start = $match.Index
    $brace = $source.IndexOf('{', $start)
    $depth = 1
    for ($end = $brace + 1; $end -lt $source.Length; $end++) {
        if ($source[$end] -eq '{') { $depth++ }
        if ($source[$end] -eq '}') { $depth-- }
        if ($depth -ne 0) { continue }
        $block = $source.Substring($start, $end - $start + 1)
        if ($file.EndsWith('_loop') -and (!$block.Contains('refresh_displays(') -or !$block.Contains('reset_display('))) {
            throw "Wrong recreation loop: $file"
        }
        [IO.File]::WriteAllText((Join-Path $run "production_$file.inc"), $block)
        return
    }
    throw "Unclosed production block: $file"
}
Export-Block 'window' 'struct frame_window_t \{'
Export-Block 'handoff' 'class capture_display_t \{'
Export-Block 'worker' 'while \(!shutdown_event->peek\(\) && images->running\(\)\) \{'
Export-Block 'image' 'if \((?:first_frame \|\| )?!requested_idr_frame \|\| images->peek\(\)\) \{'
Export-Block 'refresh' 'bool refresh_displays\('
Export-Block 'allow' 'bool allow_encoder_probing\('
$gate = [regex]::Match($source, '(?s)static int probe_encoders_impl\(\) \{.*?(    if \(!allow_encoder_probing\(\)\).*?)    std::string environment;')
if (!$gate.Success -or !$gate.Groups[1].Value.Contains('needs_encoder_reenumeration()') -or
    !$gate.Groups[1].Value.Contains('map_output_name(config::video.output_name)')) { throw 'Missing encoder enumeration gate.' }
[IO.File]::WriteAllText((Join-Path $run 'production_probe_gate.inc'), $gate.Groups[1].Value)
Export-Block 'probe' '(?m)^  int probe_encoders\(\) \{'
Export-Block 'probe_state' 'const char \*encoder_probe_state\('
$httpPath = Join-Path (Split-Path -Parent (Resolve-Path -LiteralPath $SourcePath).Path) 'nvhttp.cpp'
$http = Get-Content -LiteralPath $httpPath -Raw
if (!$http.Contains('tree.put("root.streamhub_encoder_probe", video::encoder_probe_state());')) {
    throw 'Missing serverinfo encoder result.'
}
Export-Block 'reset' 'void reset_display\('
Export-Block 'async_loop' '(?m)^ {12}(?:while|for) \([^\r\n]*capture_ctx_queue->running\(\)'
Export-Block 'sync_loop' '(?m)^ {4}(?:while|for) \([^\r\n]*encode_session_ctx_queue\.running\(\)'
$windowsPath = Join-Path (Split-Path -Parent (Resolve-Path -LiteralPath $SourcePath).Path) 'platform/windows/display_base.cpp'
$windowsSource = Get-Content -LiteralPath $windowsPath -Raw
$captured = [regex]::Match($windowsSource, 'case platf::capture_e::ok:\s*(?://[^\n]*\n\s*)*if \(!push_captured_image_cb\(std::move\(img_out\), ([^\r\n]+)\)\) \{')
if (!$captured.Success) { throw 'Missing DXGI captured-image notification.' }
[IO.File]::WriteAllText((Join-Path $run 'production_desktop.inc'), 'return ' + $captured.Groups[1].Value + ';')
Export-Block 'transfer' 'dxgi::display_ddup_ram_t::display_ddup_ram_t\(' $windowsSource
Export-Block 'current' 'bool streamhub_reuse_probe_display\(' $windowsSource
$reuse = [regex]::Match($source, '(?s)bool encoder_probe_t::validate\([^)]*\) \{(.*?)    BOOST_LOG\(info\) << "Trying encoder')
if (!$reuse.Success -or !$reuse.Groups[1].Value.Contains('streamhub_reuse_probe_display') -or
    !$reuse.Groups[1].Value.Contains('reset_display(')) { throw 'Missing capture reuse or reset.' }
[IO.File]::WriteAllText((Join-Path $run 'production_reuse.inc'), $reuse.Groups[1].Value)
foreach ($site in 'adapter_tmp, output_tmp, false','adapter, output, true') {
    $condition = [regex]::Matches($windowsSource, '(?m)^\s*if \((desc\.AttachedToDesktop && [^{;]*?test_dxgi_duplication\(' + $site + '\)\)?)\) \{')
    if ($condition.Count -ne 1) { throw "Missing or ambiguous DXGI check: $site" }
    $name = if ($site.EndsWith('false')) { 'open' } else { 'enumerate' }
    [IO.File]::WriteAllText((Join-Path $run "production_dxgi_$name.inc"), 'return ' + $condition[0].Groups[1].Value + ';')
}
$binary = Join-Path $run 'display-target-checks.exe'
# MinGW ld may not decode absolute output paths containing non-ASCII directory names.
Push-Location -LiteralPath $run
try {
    & $Compiler -std=c++17 -O1 -static -I . (Join-Path $PSScriptRoot 'DisplayTargetChecks.cpp') -o display-target-checks.exe
} finally { Pop-Location }
if ($LASTEXITCODE -ne 0) { throw 'Could not compile display checks.' }
& $binary | Tee-Object -FilePath (Join-Path $run 'result.log')
$code = $LASTEXITCODE
[ordered]@{utc=[DateTime]::UtcNow.ToString('o');sourceSha256=(Get-FileHash -LiteralPath $SourcePath).Hash;
    windowsSourceSha256=(Get-FileHash -LiteralPath $windowsPath).Hash;httpSourceSha256=(Get-FileHash -LiteralPath $httpPath).Hash;
    binarySha256=(Get-FileHash -LiteralPath $binary).Hash;exitCode=$code;scope='Native selection/retry blocks and probe status with simulated outputs; not media acceptance'} |
    ConvertTo-Json | Set-Content -LiteralPath (Join-Path $run 'evidence.json') -Encoding UTF8
exit $code
