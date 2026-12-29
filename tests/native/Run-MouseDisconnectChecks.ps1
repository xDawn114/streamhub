param([Parameter(Mandatory)][string]$SourceDir, [Parameter(Mandatory)][string]$OutputRoot,
      [string]$Compiler = 'g++')
$ErrorActionPreference = 'Stop'
$src = (Resolve-Path -LiteralPath $SourceDir).Path
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a new evidence directory.' }
$dir = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$text = Get-Content -LiteralPath "$src/input.cpp" -Raw
if (!(Select-String -LiteralPath "$src/main.cpp" -SimpleMatch 'task_pool.start(1);' -Quiet)) { throw 'Recheck input serialization' }
function Block([string]$pattern) {
    $found = [regex]::Matches($text, "(?ms)^  void $pattern \{.*?^  \}")
    if ($found.Count -ne 1) { throw "Missing or ambiguous input source: $pattern" }
    $found[0].Value
}
$blocks = @(
    foreach ($macro in 'DISABLE_LEFT_BUTTON_DELAY','ENABLE_LEFT_BUTTON_DELAY') {
        $line = [regex]::Match($text, "(?m)^#define $macro .+$")
        if (!$line.Success) { throw "missing $macro" }
        $line.Value
    }
    $buttons = [regex]::Matches($text, '(?m)^  static std::array<[^\r\n]+> mouse_press \{\};')
    if ($buttons.Count -ne 1) { throw 'Missing or ambiguous mouse state' }
    $buttons[0].Value
    if ($text.Contains('void flush_left_release(')) { Block 'flush_left_release\([^\r\n]+\)' }
    Block 'passthrough\(std::shared_ptr<input_t> &input, PNV_REL_MOUSE_MOVE_PACKET packet\)'
    Block 'passthrough\(std::shared_ptr<input_t> &input, PNV_MOUSE_BUTTON_PACKET packet\)'
    Block 'reset_mouse_buttons\(\)'
    Block 'reset_input_state\(const std::shared_ptr<input_t> &input\)'
    Block 'reset\(std::shared_ptr<input_t> &input\)'
)
$blocks | Set-Content -LiteralPath "$dir/production_mouse.inc" -Encoding utf8NoBOM
& $Compiler -std=c++20 -O2 -static -Wall -Wextra -Wno-sign-compare "-I$dir" "-iquote$src" `
    "$PSScriptRoot/MouseDisconnectChecks.cpp" -o "$dir/MouseDisconnectChecks.exe"
if ($LASTEXITCODE) { throw 'mouse disconnect test compile' }
& "$dir/MouseDisconnectChecks.exe" | Tee-Object -FilePath "$dir/result.log"
if ($LASTEXITCODE) { throw 'mouse disconnect test failed' }
