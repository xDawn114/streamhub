param(
    [Parameter(Mandatory)][string]$StockXml,
    [Parameter(Mandatory)][string]$Fixture
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $Fixture) { throw 'Use an empty, new fixture path.' }
$dir = (New-Item -ItemType Directory -Path $Fixture).FullName
$project = (Resolve-Path "$PSScriptRoot\..\..").Path
$deployment = Get-Content -LiteralPath "$project\installer\Deployment.cs" -Raw
$display = Get-Content -LiteralPath "$project\host\Display\DisplayController.cs" -Raw
$contracts = Get-Content -LiteralPath "$project\host\Runtime\Contracts.cs" -Raw
function Block($source, $regex) {
    $found = [regex]::Matches($source, '(?ms)' + $regex)
    if ($found.Count -ne 1) { throw "Missing or ambiguous: $regex" }
    $found[0].Value
}
$request = Block $contracts '^public sealed record TabletDisplayRequest\(.*?;'
$mode = Block $contracts '^public sealed record TabletDisplayMode\(.*?;'
$selection = Block $display '^internal static class TabletModeSelection.*?^}'
$defaults = Block $deployment '^    private static void CopyDriverDefaults\(.*?^    }'
$copy = Block $deployment '^    private static void CopyTree\(.*?^    }'
Add-Type -TypeDefinition @"
using System;
using System.IO;
using System.Collections.Generic;
using System.Linq;
using System.Security.Cryptography;
using System.Xml.Linq;
$request
$mode
$selection
public static class PhoneAspectChecks {
$defaults
$copy
    public static void Copy(string source, string shared) => CopyDriverDefaults(source, shared);
    public static TabletDisplayMode Choose(string xml, int w, int h, int rate, int angle) {
        var root = XDocument.Load(xml).Root;
        var global = root.Element("global").Elements("g_refresh_rate").Select(r => (int)r);
        bool portrait = angle == 90 || angle == 270;
        var modes = from r in root.Element("resolutions").Elements("resolution")
                    from hz in global.Append((int)r.Element("refresh_rate"))
                    let x = (int)r.Element("width") let y = (int)r.Element("height")
                    select new TabletDisplayMode(portrait ? y : x, portrait ? x : y, hz, angle);
        return TabletModeSelection.Select(new TabletDisplayRequest(portrait ? h : w, portrait ? w : h, rate, angle), modes);
    }
    public static string[] Sparse() {
        var passed = new List<string>();
        void Check(string id, TabletDisplayRequest request, TabletDisplayMode expected, params TabletDisplayMode[] modes) {
            foreach (var list in new[] { modes, modes.Reverse().ToArray() }) {
                var actual = TabletModeSelection.Select(request, list);
                if (actual != expected) throw new Exception(id + ": " + actual);
            }
            passed.Add(id);
        }
        Check("near-aspect", new(2400,1600,90), new(2304,1536,90,0,true), new(2400,1560,90,0), new(2304,1536,90,0));
        Check("same-aspect", new(2400,1600,90), new(2304,1536,90,0,true), new(1920,1280,90,0), new(2304,1536,90,0));
        Check("rate-cap", new(1920,1080,90), new(1920,1080,60,0,true), new(1920,1080,120,0), new(1920,1080,60,0));
        Check("all-larger", new(1280,852,60), new(1440,960,30,0,true), new(1440,960,30,0), new(1440,960,90,0), new(3096,2064,60,0));
        Check("portrait", new(1080,1920,60,270), new(1080,1920,60,270), new(1080,1920,60,90), new(1080,1920,60,270));
        return passed.ToArray();
    }
}
"@
$stock = (Get-FileHash -LiteralPath $StockXml).Hash
if ($stock -cne '5AE84FE0CB8CC7AF5D0F36BF0727920AF4F1C17139DD91A8282923FB79D83023') { throw 'Unknown fixture' }
$source = (New-Item -ItemType Directory -Path "$dir\source").FullName
$inputXml = "$source\vdd_settings.xml"
$outputXml = "$dir\new\vdd_settings.xml"
Copy-Item -LiteralPath $StockXml -Destination $inputXml
[PhoneAspectChecks]::Copy($source, "$dir\new")
$hash = (Get-FileHash -LiteralPath $outputXml).Hash
$expected = [Xml.Linq.XDocument]::Load($inputXml)
$actual = [Xml.Linq.XDocument]::Load($outputXml)
$last = $actual.Root.Element('resolutions').LastNode
if ($last.Name -ne 'resolution' -or $last.Element('width').Value -ne '1600' -or $last.Element('height').Value -ne '720' -or $last.Element('refresh_rate').Value -ne '30') { throw 'Phone mode' }
$last.Remove()
if (![Xml.Linq.XNode]::DeepEquals($actual, $expected)) { throw 'Original modes or settings changed' }
[PhoneAspectChecks]::Copy($source, "$dir\new")
if ((Get-FileHash $outputXml).Hash -cne $hash -or (Get-FileHash $inputXml).Hash -cne $stock) { throw 'Idempotence or source changed' }
$null = New-Item -ItemType Directory -Path "$dir\existing"
Copy-Item -LiteralPath $StockXml -Destination "$dir\existing\vdd_settings.xml"
[PhoneAspectChecks]::Copy($source, "$dir\existing")
if ((Get-FileHash "$dir\existing\vdd_settings.xml").Hash -cne $stock) { throw 'Existing directory overwritten' }
$expected.Root.Element('monitors').Element('count').Value = '2'
$expected.Save($inputXml)
[PhoneAspectChecks]::Copy($source, "$dir\custom")
if ((Get-FileHash "$dir\custom\vdd_settings.xml").Hash -cne (Get-FileHash $inputXml).Hash) { throw 'Custom settings changed' }
$results = foreach ($angle in 0,90,180,270) {
    foreach ($case in @(@(2800,1260,60,1600,720), @(1920,864,60,1600,720), @(1280,576,30,1600,720),
                        @(1920,1080,60,1920,1080), @(3096,2064,60,3096,2064), @(1366,768,60,1366,768))) {
        $w,$h,$rate,$x,$y = $case
        $bw,$bh = if ($x -eq 1600) { 1366,768 } else { $x,$y }
        if ($angle -in 90,270) { $x,$y = $y,$x; $bw,$bh = $bh,$bw }
        $before = [PhoneAspectChecks]::Choose($StockXml,$w,$h,$rate,$angle)
        $after = [PhoneAspectChecks]::Choose($outputXml,$w,$h,$rate,$angle)
        if ($before.Width -ne $bw -or $before.Height -ne $bh -or $before.RefreshRate -ne $rate -or
            $after.Width -ne $x -or $after.Height -ne $y -or $after.RefreshRate -ne $rate -or $after.Orientation -ne $angle) {
            throw "Unexpected mode for $case at $angle : $before -> $after"
        }
        [ordered]@{ requestLandscape=@($w,$h); angle=$angle; hz=$rate; before=@($bw,$bh); after=@($x,$y) }
    }
}
# HubDisplayCapabilities rounds the scaled 3096x2064 panel to even sides before /prepare.
$presets = foreach ($angle in 0,90,180,270) {
    foreach ($case in @(@(1280,852,30,1366,768), @(1920,1280,60,1920,1080), @(2560,1706,60,2560,1440), @(3096,2064,60,3096,2064))) {
        $w,$h,$rate,$x,$y = $case
        if ($angle -in 90,270) { $x,$y = $y,$x }
        $before = [PhoneAspectChecks]::Choose($StockXml,$w,$h,$rate,$angle)
        $after = [PhoneAspectChecks]::Choose($outputXml,$w,$h,$rate,$angle)
        $pass = $before.Equals($after) -and $before.Width -eq $x -and $before.Height -eq $y -and
            $before.RefreshRate -eq $rate -and $before.Orientation -eq $angle -and $before.Degraded -eq ($w -ne 3096)
        [ordered]@{requestLandscape=@($w,$h); angle=$angle; hz=$rate; stock=$before; fresh=$after; pass=$pass}
    }
}
[ordered]@{stock=$stock; generated=$hash; originalSettingsPreserved=$true; existingPreserved=$true; customPreserved=$true;
    idempotent=$true; cases=$results; presets=$presets; sparse=[PhoneAspectChecks]::Sparse(); installed=$false
    controller=(Get-FileHash "$project\host\Display\DisplayController.cs").Hash; test=(Get-FileHash $PSCommandPath).Hash
} | ConvertTo-Json -Depth 5 | Out-File -LiteralPath "$dir\aspect.json" -Encoding ascii -NoClobber
$failed = @($presets | Where-Object { !$_.pass })
if ($failed.Count) { throw "$($failed.Count) / $($presets.Count) tablet preset choices mismatched" }
"PASS modes=$($results.Count) tabletPresets=$($presets.Count) fresh, custom, existing, repeated; no driver loaded"
