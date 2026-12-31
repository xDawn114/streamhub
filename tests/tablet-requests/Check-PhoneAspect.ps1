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
$profile = Block $deployment '^    internal enum PanelChange .*?^    private static byte\[\]\? ReadDisplayProfile\(.*?^    }'
$upgrade = Block $deployment '^    internal static string\? UpdatePanelProfile\(.*?^    }'
$extend = Block $deployment '^    private static byte\[\] CreatePanelProfile\(.*?^    }'
$copy = Block $deployment '^    private static void CopyTree\(.*?^    }'
Add-Type -TypeDefinition @"
#nullable enable annotations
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
$profile
$upgrade
$extend
$copy
    public static void Copy(string source, string shared) => CopyDriverDefaults(source, shared);
    public static string Upgrade(string shared, bool accept, bool shouldAsk, string? change = null,
        bool missing = false, string expected = "AddSizes") {
        bool asked = false;
        int checks = 0;
        string? backup;
        try {
            backup = UpdatePanelProfile(Path.GetDirectoryName(shared)!, shared, missing, action => {
                if (asked || !shouldAsk || action.ToString() != expected) throw new Exception("Unexpected confirmation: " + action);
                asked = true;
                if (!string.IsNullOrEmpty(change) && change != "device") File.AppendAllText(Path.Combine(shared, change), " ");
                return accept;
            }, () => ++checks == 1 || change != "device");
        } catch (IOException) when (asked && !string.IsNullOrEmpty(change)) { return "changed"; }
        if (asked != shouldAsk || (backup != null) != (shouldAsk && accept)) throw new Exception("Upgrade consent mismatch");
        return backup ?? "skipped";
    }
    public static TabletDisplayMode Choose(string xml, int w, int h, int rate, int angle) {
        var root = XDocument.Load(xml).Root;
        var global = root.Element("global").Elements("g_refresh_rate").Select(r => (int)r);
        bool portrait = angle == 90 || angle == 270;
        var modes = from r in root.Element("resolutions").Elements("resolution")
                    from hz in global.Concat(r.Elements("refresh_rate").Select(x => (int)x))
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
        Check("prefer-smaller-fit", new(1800,1200,60), new(1728,1152,60,0,true), new(1728,1152,60,0), new(1920,1280,60,0), new(1792,1120,60,0));
        Check("legacy-no-upgrade", new(1920,1280,60), new(1920,1080,60,0,true), new(1920,1080,60,0), new(3096,2064,60,0));
        Check("no-tiny-fallback", new(1920,1440,60), new(1920,1200,60,0,true), new(800,600,60,0), new(1920,1200,60,0), new(2560,1920,60,0));
        Check("no-tiny-legacy", new(1920,1440,60), new(1920,1080,60,0,true), new(800,600,60,0), new(1920,1080,60,0));
        Check("90-on-60-only", new(1920,1280,90), new(1920,1280,60,0,true), new(1920,1280,60,0), new(1920,1080,90,0));
        Check("90-request-at-60", new(1280,1920,90,90), new(1280,1920,60,90,true), new(1280,1920,60,90), new(1280,1920,120,90));
        Check("avoid-higher-load", new(1920,1440,60), new(1920,1080,60,0,true), new(800,600,60,0), new(1920,1080,60,0), new(2560,1440,60,0));
        Check("low-memory-3-2", new(1920,1280,90), new(1728,1152,90,0,true), new(1920,1080,90,0), new(1728,1152,90,0));
        Check("near-under-budget", new(1920,1196,60), new(1600,1000,60,0,true), new(1920,1200,60,0), new(1600,1000,60,0), new(1920,1080,60,0));
        Check("long-edge-limit", new(1920,1282,90), new(1728,1152,90,0,true), new(2000,1336,90,0), new(1728,1152,90,0));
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
Copy-Item -LiteralPath $StockXml -Destination "$dir\vdd_settings.xml"
[PhoneAspectChecks]::Copy($source, "$dir\new")
$hash = (Get-FileHash -LiteralPath $outputXml).Hash
$expected = [Xml.Linq.XDocument]::Load($inputXml)
$actual = [Xml.Linq.XDocument]::Load($outputXml)
$sizes = @('1200x800','1248x832','1728x1152','1920x1280','2400x1600','1280x800','1600x1000','1920x1200','2560x1600',
    '1280x960','1600x1200','1920x1440','2560x1920','1680x1200','1904x1360','2520x1800','1280x768','1920x1152','1280x720','1600x900',
    '1800x1152','1820x1196','2380x1564','1920x1320','1872x1324','2480x1752','1440x1440','1552x1440','1600x1440',
    '1624x1440','1664x1456','1680x1440','1680x1400','1600x1280','1440x720','1920x960','1776x864','1900x900',
    '1872x864','2496x1152','1848x840','2464x1120','1600x720','1920x864','2560x1152','1640x720','1904x816','1760x720',
    '1840x720','1872x688')
$oldSizes = @($expected.Root.Element('resolutions').Elements('resolution') | ForEach-Object {
    $_.Element('width').Value + 'x' + $_.Element('height').Value
})
$allSizes = @($oldSizes + $sizes)
$rates = @()
if (@($actual.Root.Element('global').Elements('g_refresh_rate')).Count) { throw 'Global rates multiply every mode' }
foreach ($size in $allSizes) {
    $modes = @($actual.Root.Element('resolutions').Elements('resolution') | Where-Object {
        ($_.Element('width').Value + 'x' + $_.Element('height').Value) -eq $size
    })
    if ($modes.Count -ne 1) { throw "Missing or duplicate mode: $size" }
    $hz = @($modes[0].Elements('refresh_rate') | ForEach-Object { [int]$_.Value })
    if ($hz[0] -ne 60 -or @($hz | Sort-Object -Unique).Count -ne $hz.Count -or
        @($hz | Where-Object { $_ -notin 30,60,90 }).Count) { throw "Invalid refresh rates: $size" }
    $rates += $hz
    $modes[0].Remove()
}
if ($rates.Count -ge 96 -or $allSizes.Count -ne 56 -or $actual.Root.Element('resolutions').HasElements) {
    throw "Unexpected catalog: $($allSizes.Count) sizes, $($rates.Count) modes"
}
foreach ($name in 'global','resolutions') {
    $actual.Root.Element($name).Remove()
    $expected.Root.Element($name).Remove()
}
if (![Xml.Linq.XNode]::DeepEquals($actual, $expected)) { throw 'Unrelated driver settings changed' }
$expected = [Xml.Linq.XDocument]::Load($inputXml)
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
$dll = Join-Path (Split-Path -Parent (Resolve-Path -LiteralPath $StockXml).Path) 'MttVDD.dll'
foreach ($name in 'existing','custom','legacy','xml-change','dll-change','other-driver') {
    $shared = Join-Path $dir $name
    if (!(Test-Path -LiteralPath $shared)) {
        $null = New-Item -ItemType Directory -Path $shared
        Copy-Item -LiteralPath $StockXml -Destination "$shared\vdd_settings.xml"
    }
    Copy-Item -LiteralPath $dll -Destination $shared
}
$old = "$dir\existing\vdd_settings.xml"
$null = [PhoneAspectChecks]::Upgrade("$dir\existing",$false,$true)
if ((Get-FileHash $old).Hash -cne $stock) { throw 'Declined update wrote XML' }
$backup = [PhoneAspectChecks]::Upgrade("$dir\existing",$true,$true)
if ((Get-FileHash $old).Hash -cne $hash -or (Get-FileHash $backup).Hash -cne $stock) { throw 'Upgrade or backup mismatch' }
$null = [PhoneAspectChecks]::Upgrade("$dir\existing",$true,$false)
$null = [PhoneAspectChecks]::Upgrade("$dir\custom",$true,$false)
if ((Get-FileHash "$dir\custom\vdd_settings.xml").Hash -cne (Get-FileHash $inputXml).Hash) { throw 'Custom settings overwritten' }
$legacy = [Xml.Linq.XDocument]::Load($StockXml)
$legacy.Root.Element('resolutions').Add([Xml.Linq.XElement]::Parse('<resolution><width>1600</width><height>720</height><refresh_rate>30</refresh_rate></resolution>'))
$legacy.Save("$dir\legacy\vdd_settings.xml")
$legacyBackup = [PhoneAspectChecks]::Upgrade("$dir\legacy",$true,$true)
if (![Xml.Linq.XNode]::DeepEquals($legacy,[Xml.Linq.XDocument]::Load($legacyBackup))) { throw 'Legacy backup changed' }
$updated = [Xml.Linq.XDocument]::Load("$dir\legacy\vdd_settings.xml")
if (@($updated.Root.Element('resolutions').Elements('resolution')).Count -ne ($sizes.Count + 6)) { throw 'Duplicate legacy mode' }
[IO.File]::AppendAllText("$dir\other-driver\MttVDD.dll", " ")
$null = [PhoneAspectChecks]::Upgrade("$dir\other-driver",$true,$false)
if ([PhoneAspectChecks]::Upgrade("$dir\xml-change",$true,$true,'vdd_settings.xml') -ne 'changed' -or
    [PhoneAspectChecks]::Upgrade("$dir\dll-change",$true,$true,'MttVDD.dll') -ne 'changed') { throw 'Concurrent modification ignored' }
if ((Get-FileHash "$dir\dll-change\vdd_settings.xml").Hash -cne $stock -or
    [IO.File]::ReadAllText("$dir\xml-change\vdd_settings.xml") -cne ([IO.File]::ReadAllText($StockXml) + ' ') -or
    @(Get-ChildItem $dir -Recurse -Filter '*.bak').Count -ne 2 -or @(Get-ChildItem $dir -Recurse -Filter '*.tmp').Count) {
    throw 'Unsafe upgrade or staging residue'
}
$oldProfiles = @(
    @('base', 'EA5B5903AC524FACF62C78D4874474902B139CF1F8EDA5ADACF05B4B611D2605'),
    @('legacy', '1EB21F950B4E2D7312C8C6EC74B8F82F3B18FA066AABCFF48270920CF66559D7')
)
foreach ($item in $oldProfiles) {
    $kind,$oldHash = $item
    $folder = (New-Item -ItemType Directory -Path "$dir\old-$kind").FullName
    Copy-Item -LiteralPath $dll -Destination $folder
    $path = "$folder\vdd_settings.xml"
    # Recreate the original ordering, including the single-size legacy upgrade.
    $v196 = [Xml.Linq.XDocument]::Load($StockXml)
    $order = if ($kind -eq 'legacy') { @('1600x720') + @($sizes | Where-Object { $_ -ne '1600x720' }) } else { $sizes }
    foreach ($size in $order) {
        $w,$h = $size -split 'x'
        $v196.Root.Element('resolutions').Add([Xml.Linq.XElement]::Parse(
            "<resolution><width>$w</width><height>$h</height><refresh_rate>30</refresh_rate></resolution>"))
    }
    $v196.Save($path)
    if ((Get-FileHash $path).Hash -ne $oldHash) { throw "Old template differs: $kind" }
    $edited = (New-Item -ItemType Directory -Path "$dir\edited-$kind").FullName
    Copy-Item -LiteralPath $dll -Destination $edited
    $editedXml = Join-Path $edited 'vdd_settings.xml'
    $v196.Root.Element('monitors').Element('count').Value = '2'
    $v196.Save($editedXml)
    $customHash = (Get-FileHash $editedXml).Hash
    $null = [PhoneAspectChecks]::Upgrade($edited,$true,$false,$null,$true)
    if ((Get-Item $editedXml).Length -ne (Get-Item $path).Length -or $customHash -eq $oldHash -or
        (Get-FileHash $editedXml).Hash -ne $customHash) { throw 'Same-size custom template confused with stock' }
    $null = [PhoneAspectChecks]::Upgrade($folder,$true,$false)
    $null = [PhoneAspectChecks]::Upgrade($folder,$false,$true,$null,$true,'ReduceRates')
    if ([PhoneAspectChecks]::Upgrade($folder,$true,$true,'device',$true,'ReduceRates') -ne 'changed' -or
        (Get-FileHash $path).Hash -ne $oldHash -or @(Get-ChildItem $folder -Filter '*.bak').Count) {
        throw 'Active, declined or replaced device configuration changed'
    }
    $saved = [PhoneAspectChecks]::Upgrade($folder,$true,$true,$null,$true,'ReduceRates')
    if ((Get-FileHash $saved).Hash -ne $oldHash -or (Get-FileHash $path).Hash -ne $hash) { throw 'Repair did not preserve original' }
    $null = [PhoneAspectChecks]::Upgrade($folder,$true,$false)
    $null = [PhoneAspectChecks]::Upgrade($folder,$false,$true,$null,$true,'RestoreStock')
    $compactBackup = [PhoneAspectChecks]::Upgrade($folder,$true,$true,$null,$true,'RestoreStock')
    if ((Get-FileHash $compactBackup).Hash -ne $hash -or (Get-FileHash $path).Hash -ne $stock -or
        (Get-FileHash $saved).Hash -ne $oldHash -or @(Get-ChildItem $folder -Filter '*.bak').Count -ne 2) {
        throw 'Exact stock recovery or backup failed'
    }
    $null = [PhoneAspectChecks]::Upgrade($folder,$true,$false,$null,$true)
}
foreach ($name in 'custom','dll-change','xml-change','other-driver') {
    $null = [PhoneAspectChecks]::Upgrade("$dir\$name",$true,$false,$null,$true)
}
if (@(Get-ChildItem $dir -Recurse -Filter '*.tmp').Count) { throw 'Repair staging residue' }
$results = foreach ($angle in 0,90,180,270) {
    foreach ($case in @(@(2800,1260,60,2560,1152), @(1920,864,60,1920,864), @(1280,576,30,1600,720),
                        @(1920,886,60,1872,864),
                        @(1920,1080,60,1920,1080), @(3096,2064,60,3096,2064), @(1366,768,60,1366,768))) {
        $w,$h,$rate,$x,$y = $case
        $bw,$bh = if ($w -eq 2800) { 2560,1440 } elseif ($w / $h -gt 2) { 1366,768 } else { $x,$y }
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
    foreach ($case in @(@(1280,852,30,1366,768,1248,832), @(1920,1280,60,1920,1080,1920,1280),
                        @(2560,1706,60,2560,1440,2400,1600), @(3096,2064,60,3096,2064,3096,2064),
                        @(1920,1200,60,1920,1080,1920,1200), @(1920,1440,60,1920,1080,1920,1440),
                        @(1920,1280,90,1920,1080,1920,1280), @(1920,1200,90,1920,1080,1920,1200),
                        @(1920,1440,90,1920,1080,1920,1440))) {
        $w,$h,$rate,$x,$y,$nx,$ny = $case
        if ($angle -in 90,270) { $x,$y = $y,$x; $nx,$ny = $ny,$nx }
        $before = [PhoneAspectChecks]::Choose($StockXml,$w,$h,$rate,$angle)
        $after = [PhoneAspectChecks]::Choose($outputXml,$w,$h,$rate,$angle)
        $pass = $before.Width -eq $x -and $before.Height -eq $y -and
            $before.RefreshRate -eq $rate -and $before.Orientation -eq $angle -and $before.Degraded -eq ($w -ne 3096) -and
            $after.Width -eq $nx -and $after.Height -eq $ny -and $after.RefreshRate -eq $rate -and
            $after.Orientation -eq $angle -and $after.Degraded -eq ($w -ne [Math]::Max($nx,$ny))
        [ordered]@{requestLandscape=@($w,$h); angle=$angle; hz=$rate; stock=$before; fresh=$after; pass=$pass}
    }
}
$exact = @(@(3048,2032),@(3096,2064),@(2560,1600),@(1280,800),@(2048,1536),@(2800,2000),
           @(2000,1200),@(1920,1080),@(2160,1080),@(2220,1080),@(2340,1080),@(2400,1080),
           @(2460,1080),@(2520,1080),@(2640,1080),@(2880,1920),@(3120,2080),@(1920,1200),
           @(2880,1800),@(2800,1840),@(2000,1280),@(2560,1760),@(2160,1440),@(2280,1080),
           @(2376,1080),@(1440,720),@(1200,800),@(2240,1960),@(1920,1920),@(2208,1840))
$near = @(@(2800,1752),@(3000,2120),@(2732,2048),@(2880,1792),@(1340,800),
          @(2412,1080),@(2712,1220),@(2772,1240),@(3200,1440),@(2556,1179),
          @(2176,1812),@(2208,1768),@(2480,2200),@(2160,1856),@(2440,2268),
          @(2496,2224),@(2316,904),@(2268,832),@(2376,968))
$panels = foreach ($angle in 0,90,180,270) {
    foreach ($hz in 60,90) {
        foreach ($panel in ($exact + $near)) {
            $pw,$ph = $panel
            $w = [Math]::Min(1920,$pw)
            $h = 2 * [int][Math]::Round(($ph * $w / $pw) / 2, [MidpointRounding]::AwayFromZero)
            $actualMode = [PhoneAspectChecks]::Choose($outputXml,$w,$h,$hz,$angle)
            $x,$y = if ($angle -in 90,270) { $actualMode.Height,$actualMode.Width } else { $actualMode.Width,$actualMode.Height }
            $offset = [Math]::Abs($x * $ph - $y * $pw) / [Math]::Max($x * $ph, $y * $pw)
            if (($exact -contains $panel -and $offset -ne 0) -or $offset -gt 0.01 -or
                $x -gt $w -or $x * $y -gt $w * $h -or 2 * $x * $y -lt $w * $h -or
                $actualMode.RefreshRate -ne $hz -or $actualMode.Orientation -ne $angle) {
                throw "Unexpected fit: $panel at $angle / $hz -> $actualMode"
            }
            [ordered]@{panel=$panel; request=@($w,$h); angle=$angle; hz=$hz; mode=$actualMode; aspectError=$offset}
        }
    }
}
[ordered]@{stock=$stock; generated=$hash; unrelatedSettingsPreserved=$true; existingPreserved=$true; customPreserved=$true;
    displayModes=$rates.Count; sizes=$allSizes.Count; at90=@($rates | Where-Object { $_ -eq 90 }).Count; previousTemplates=$oldProfiles.Count;
    sameSizeCustomPreserved=$true; deviceReplacementBlocked=$true; stockRestored=$true;
    panels=$panels; upgradeConsentAndBackup=$true; concurrentChangesPreserved=$true;
    idempotent=$true; cases=$results; presets=$presets; sparse=[PhoneAspectChecks]::Sparse(); installed=$false
    controller=(Get-FileHash "$project\host\Display\DisplayController.cs").Hash; test=(Get-FileHash $PSCommandPath).Hash
} | ConvertTo-Json -Depth 5 | Out-File -LiteralPath "$dir\aspect.json" -Encoding ascii -NoClobber
$failed = @($presets | Where-Object { !$_.pass })
if ($failed.Count) { throw "$($failed.Count) / $($presets.Count) tablet preset choices mismatched" }
"PASS catalog=$($rates.Count) sizes=$($allSizes.Count) modes=$($results.Count) tabletPresets=$($presets.Count) panelFits=$($panels.Count) fresh, custom, existing, repeated, upgrade, 196 repair and restore; no driver loaded"
