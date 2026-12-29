param(
    [Parameter(Mandatory)][string]$SourcePath,
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$Compiler = 'g++'
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputRoot) { throw 'Use a new evidence directory.' }
$run = (New-Item -ItemType Directory -Path $OutputRoot).FullName
$source = Get-Content -Raw -LiteralPath $SourcePath
function Extract([string]$name, [string]$pattern) {
    $block = [regex]::Matches($source, '(?ms)' + $pattern)
    if ($block.Count -ne 1) { throw "Missing or ambiguous production block: $name" }
    [IO.File]::WriteAllText((Join-Path $run "$name.inc"), $block[0].Value)
}
Extract 'update_box' '^  static HRESULT desktop_update_box\(.*?^  \}'
Extract 'reuse' '^        const bool reuse_texture = [^;]+;'
Extract 'copy' '^        D3D11_BOX box;.*?CopyResource\(texture.get\(\), src.get\(\)\);\s*\}'
Extract 'cursor_box' '^  static D3D11_BOX cursor_box\(.*?^  \}'
Extract 'stage' '^          t.Width = [^;]+;\s+t.Height = [^;]+;'
Extract 'dimensions' '^        if \(desc.Width != .*?^        \}'
Extract 'desktop_pitch' '^  static int desktop_pitch\(.*?^  \}'
Extract 'copy_desktop' '^  static void copy_desktop\(.*?^  \}'
Extract 'take' '^    const auto previous = std::exchange\(previous_image, \{\}\);'
Extract 'send' '^      copy_desktop\(img_info,.*?^      img->desktop_cursor = D3D11_BOX \{\};'
Extract 'allocate' '^      img->desktop_cursor.reset\(\);'
Extract 'dummy' '^    static_cast<img_t \*>\(img\)->desktop_cursor.reset\(\);'
$test = Join-Path $PSScriptRoot 'DesktopUpdateChecks.cpp'
Push-Location -LiteralPath $run
try {
    & $Compiler -std=c++17 -O1 -static -Wall -Wextra -Werror -I . $test -o desktop-update-checks.exe
} finally { Pop-Location }
if ($LASTEXITCODE) { throw 'Could not compile desktop update checks.' }
$binary = Join-Path $run 'desktop-update-checks.exe'
& $binary | Tee-Object -FilePath (Join-Path $run 'result.log')
$code = $LASTEXITCODE
[ordered]@{
    utc=[DateTime]::UtcNow.ToString('o'); sourceSha256=(Get-FileHash -LiteralPath $SourcePath).Hash
    testSha256=(Get-FileHash -LiteralPath $test).Hash; binarySha256=(Get-FileHash -LiteralPath $binary).Hash
    exitCode=$code; scope='DDX RAM update selection, simulated DXGI calls, texture dimensions, four rotations, byte-checked production RAM copies and pointer restoration'
} | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $run 'evidence.json') -Encoding UTF8
exit $code
