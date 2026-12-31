#requires -Version 7.4
param([Parameter(Mandatory)][string]$Fixture)
$ErrorActionPreference = 'Stop'
$project = (Resolve-Path "$PSScriptRoot\..\..").Path
$dir = (New-Item -ItemType Directory -Path $Fixture).FullName
foreach ($source in 'host\Display\DisplayController.cs','host\Runtime\Contracts.cs') {
    Copy-Item -LiteralPath "$project\$source" -Destination $dir
}
$display = Get-Content -Raw -LiteralPath "$dir\DisplayController.cs"
$contracts = Get-Content -Raw -LiteralPath "$dir\Contracts.cs"
$records = [regex]::Matches($contracts, '(?m)^(?:public|internal) sealed record TabletDisplay(?:Mode|Request|Negotiation)\(.*?;')
$imports = [regex]'(?ms)^    \[DllImport\("user32.dll"[^\n]*\n(?:    \[return:[^\n]*\n)?    private static extern [^;]+;'
if ($records.Count -ne 3 -or $imports.Matches($display).Count -ne 8) { throw 'Unexpected display interface' }
$display = $imports.Replace($display, '')
$display = $display.Remove($display.IndexOf('    [DllImport("cfgmgr32.dll"'),
    $display.IndexOf('    internal static Guid TabletOutputId') - $display.IndexOf('    [DllImport("cfgmgr32.dll"'))
if ($display -match 'DllImport|LibraryImport|\bextern\b') { throw 'Native calls must be absent' }
$display = $display.Replace('using StreamHub.Host.Runtime;', '')
$display = $display.Replace('using var adapter = Registry.LocalMachine.OpenSubKey(primary.Key[machine.Length..]);', '')
$display = $display.Replace('adapter?.GetValue("HardwareInformation.MemorySize")', 'memoryBytes')
if ($display.Contains('Registry.LocalMachine')) { throw 'Unexpected registry access' }
$stub = @'
public static partial class DisplayController
{
    private const string Tablet = "VDD", Monitor = @"\\?\DISPLAY#MTT1337#fixture";
    private static readonly Guid Output = new("f0b5053a-8039-5928-ab16-119acf535db8");
    private static Guid ReadTabletOutput(string monitorPath)
    {
        if (scenario == "missing-instance") throw new InvalidOperationException("missing instance");
        if (monitorPath != Monitor) throw new Exception("wrong monitor");
        if (scenario == "clone-before-id" && detachChecks > 0 || scenario == "clone-after-id" && detaches > 0) return Guid.Empty;
        return Output;
    }
    private static Mode current;
    private static object? memoryBytes;
    private static bool attached, active;
    private static string scenario = "";
    private static int activations, rotations, queries, activeQueries, scans;
    private static readonly List<Mode> catalog = new();

    private static bool EnumDisplayDevices(string? name, uint index, ref Device device, uint flags)
    {
        if (CloneCase) return CloneDevice(name, index, ref device);
        if (name == Tablet && scenario.StartsWith("missing-")) return false;
        if (name != null) { device.Id = name == Tablet ? Monitor : "DISPLAY#LCD"; return index == 0; }
        device.Name = index == 0 ? "LCD" : Tablet;
        device.Id = index == 0 ? @"PCI\LCD" : scenario == "missing-foreign" ? @"ROOT\MttVDD2" : @"ROOT\MttVDD";
        if (index == 0 && scenario == "vmware")
        {
            device.Id = @"PCI\VEN_15AD&DEV_0405";
            device.Key = @"\Registry\Machine\System\CurrentControlSet\Control\Video\fixture\0000";
        }
        device.Flags = index == 0 ? Attached | Primary : attached ? Attached : 0;
        return index < (scenario == "missing-two-adapters" ? 3 : 2);
    }
    private static bool EnumDisplaySettingsEx(string name, int index, ref Mode mode, uint flags)
    {
        if (name == "HDMI") { mode = new Mode { Width = 1280, Height = 1024, X = 1920, Bits = 32, Frequency = 75 }; return index == -1; }
        if (name == Tablet && index == 0) scans++;
        if (name == Tablet && index >= 0 && catalog.Count != 0)
        {
            if (index >= catalog.Count) return false;
            mode = catalog[index];
            if (flags == 2)
            {
                (mode.Width, mode.Height) = (mode.Height, mode.Width);
                mode.Orientation = 1;
            }
            return true;
        }
        mode = name == Tablet ? current : new Mode { Width = 1920, Height = 1080, Bits = 32, Frequency = 60 };
        return index == -1 || index == 0;
    }
    private static int GetDisplayConfigBufferSizes(uint flags, out uint paths, out uint modes)
    { paths = modes = CloneCase ? 8u : 2u; return 0; }
    private static int QueryDisplayConfig(uint flags, ref uint pathCount, ConfigPath[] paths,
        ref uint modeCount, ConfigMode[] modes, IntPtr topologyId)
    {
        queries++;
        if (flags == 2) activeQueries++;
        if (CloneCase) return CloneConfig(flags, ref pathCount, paths, ref modeCount, modes);
        paths[0].Flags = 1;
        paths[0].Target.Available = 1;
        paths[1].Flags = active ? 1u : 0;
        paths[1].Source.Id = scenario is "wrong-source" or "missing-source" ? 2u : 1;
        paths[1].Target.Id = scenario is "wrong-target" or "missing-target" ? 2u : 1;
        paths[1].Target.Available = scenario == "missing-unavailable" ? 0 : 1;
        if (scenario == "missing-shared") paths[0].Source.Id = 1;
        if (scenario == "missing-duplicate") paths[0].Target.Id = 1;
        if (scenario == "missing-stale") paths[1].Flags = 1;
        if (scenario == "missing-query") return 31;
        if (flags == 2 && !active) pathCount = 1;
        return 0;
    }
    private static int GetConfigName(ref ConfigTargetName name)
    { name.MonitorPath = CloneCase ? CloneMonitor(name.Header.Id) : name.Header.Id == 1 ? Monitor : "DISPLAY#LCD"; return 0; }
    private static int GetConfigName(ref ConfigSourceName name)
    { name.Name = name.Header.Id == 1 ? Tablet : CloneCase && name.Header.Id == 2 ? "HDMI" : "LCD"; return 0; }
    private static int SetDisplayConfig(uint pathCount, ConfigPath[] paths, uint modeCount, ConfigMode[] modes, uint flags)
    {
        if (CloneCase) return CloneSet(paths, modes, flags);
        if ((flags & SdcApply) == 0) return 0;
        if (pathCount != 2 || paths[1].Source.Id != 1 || paths[1].Target.Id != 1) throw new Exception("Unexpected apply");
        var planned = modes[paths[1].Source.ModeIndex];
        current.Width = planned.Width; current.Height = planned.Height;
        activations++;
        attached = active = true;
        return 0;
    }
    private static int ChangeDisplaySettingsEx(string name, ref Mode mode, IntPtr hwnd, uint flags, IntPtr param)
    {
        if (name != Tablet) throw new Exception("Unexpected source");
        if (CloneCase && cloned) throw new Exception("A shared display source must never receive a mode change");
        if (flags == 0) { rotations++; current = mode; }
        return 0;
    }
    private static bool CloneCase => scenario.StartsWith("clone-");
    private static bool ExtraScreen => scenario is "clone-right" or "clone-secondary" or "clone-three";
    private static bool cloned, changed;
    private static int detachChecks, detaches, legacyLag, releases;
    private static string CloneMonitor(uint id) => id switch {
        0 => scenario == "clone-unknown" ? "" : @"\\?\DISPLAY#LCD#A",
        1 => scenario == "clone-swapped" && detachChecks > 0 ? @"\\?\DISPLAY#MTT1337#swapped" : Monitor,
        2 => @"\\?\DISPLAY#HDMI#B",
        _ => @"\\?\DISPLAY#MTT1337#second"
    };
    private static bool CloneDevice(string? name, uint index, ref Device device)
    {
        if (name == null && index == 0 && !cloned && legacyLag > 0) legacyLag--;
        if (name != null)
        {
            if (name == Tablet && (cloned || legacyLag > 0)) return false;
            if (index == 0) { device.Id = CloneMonitor(name == Tablet ? 1u : name == "HDMI" ? 2u : 0u); return true; }
            if ((!cloned && legacyLag == 0) || index != 1 || scenario == "clone-hidden" || name != (scenario == "clone-secondary" ? "HDMI" : "LCD")) return false;
            device.Id = Monitor;
            return true;
        }
        device.Name = index == 0 ? "LCD" : index == 1 ? Tablet : "HDMI";
        device.Id = index == 1 ? @"ROOT\MttVDD" : scenario == "clone-no-panel" ? @"ROOT\OTHER" : @"PCI\LCD";
        device.Flags = index == 0 ? Attached | Primary : index == 2 || attached ? Attached : 0;
        return index < (ExtraScreen && scenario != "clone-three" ? 3 : 2);
    }
    private static int CloneConfig(uint flags, ref uint pathCount, ConfigPath[] paths, ref uint modeCount, ConfigMode[] modes)
    {
        uint count = 0;
        void Path(uint source, uint target, bool live)
        {
            var pos = source == 0 ? 0 : source == 1 ? current.X : 1920;
            if (changed || scenario == "clone-race" && detachChecks > 0) pos += 8;
            modes[source] = new ConfigMode { Type = 1, Id = source, X = pos, Width = source == 2 ? 1280u : 1920u, Height = 1080, PixelFormat = 4 };
            modes[4+target] = new ConfigMode { Type = 2, Id = target, Raw0 = 12345 + target };
            paths[count++] = new ConfigPath { Flags = live ? 1u : 0,
                Source = new ConfigSource { Id = source, ModeIndex = source },
                Target = new ConfigTarget { Id = target, Available = 1, ModeIndex = 4 + target, Rotation = 1, Scaling = 1,
                    Refresh = new Rational { Numerator = target == 2 ? 75u : 60u, Denominator = 1 } } };
        }
        Path(0, 0, true);
        if (flags == 1 || active)
        {
            Path(!cloned ? 1u : scenario == "clone-secondary" ? 2u : 0u, 1, active);
            if (scenario == "clone-cross-adapter")
            {
                modes[5].Adapter = paths[1].Target.Adapter = new AdapterId { High = 1, Low = 7 };
                if (!cloned) modes[1].Adapter = paths[1].Source.Adapter = paths[1].Target.Adapter;
            }
        }
        if (scenario == "clone-virtual") paths[0].Target.Technology = 17;
        if (scenario == "clone-wireless") paths[0].Target.Technology = 15;
        if (scenario == "clone-unavailable") paths[1].Target.Available = 0;
        if (ExtraScreen) Path(scenario == "clone-three" ? 0u : 2u, 2, true);
        if (scenario == "clone-ambiguous" && flags == 1) Path(3, 3, false);
        if (scenario == "clone-no-mode") paths[0].Target.ModeIndex = uint.MaxValue;
        if (scenario == "clone-external" && detaches > 0) modes[4].Raw0++;
        pathCount = count; modeCount = 8;
        return 0;
    }
    private static int CloneSet(ConfigPath[] paths, ConfigMode[] modes, uint flags)
    {
        bool apply = (flags & SdcApply) != 0;
        bool release = !cloned && active && paths.All(p => p.Target.Id != 1);
        if (flags != (SdcUseSuppliedDisplayConfig | (apply ? SdcApply : SdcValidate) | (release && apply ? SdcSaveToDatabase : 0)))
            throw new Exception("A connection must not persist or globally reset the topology");
        var keep = ExtraScreen ? new uint[]{ 0, 2 } : new uint[]{ 0 };
        if (!paths.Select(p => p.Target.Id).SequenceEqual(cloned || release ? keep : keep.Append(1u)) ||
            paths.Take(keep.Length).Any(p => p.Source.Id != (scenario == "clone-three" ? 0 : p.Target.Id) ||
                modes[p.Target.ModeIndex].Raw0 != 12345 + p.Target.Id || modes[p.Source.ModeIndex].X != (p.Source.Id == 0 ? 0 : 1920)))
            throw new Exception("Unexpected change to an existing path or mode");
        if (release)
        {
            if (apply) { releases++; attached = active = false; }
        }
        else if (cloned)
        {
            if (!apply) { detachChecks++; return scenario == "clone-rejected" ? 31 : 0; }
            detaches++;
            if (scenario == "clone-denied") return 5;
            cloned = attached = active = false;
            if (scenario == "clone-lag") legacyLag = 3;
        }
        else if (apply)
        {
            if (paths[^1].Source.Id != 1) throw new Exception("Tablet reused a physical source");
            var mode = modes[paths[^1].Source.ModeIndex];
            current.Width = mode.Width; current.Height = mode.Height; current.X = mode.X; current.Y = mode.Y;
            activations++; attached = active = true;
        }
        return 0;
    }
    public static object ExerciseClone(string fault)
    {
        scenario = "clone-" + fault;
        catalog.Clear();
        cloned = active = true; attached = false;
        changed = false; legacyLag = 0;
        current = new Mode { Width = 1920, Height = 1080, Bits = 32, Frequency = 60 };
        detachChecks = detaches = activations = rotations = releases = 0;
        var stages = new List<TabletDisplayStage>();
        int angle = fault switch { "portrait" => 90, "inverted" => 180, "left" => 270, _ => 0 };
        var request = angle % 180 != 0 ? new TabletDisplayRequest(1080,1920,60,angle) : new TabletDisplayRequest(1920,1080,60,angle);
        string error = "";
        bool connected = false;
        try
        {
            if (fault == "dry") TestExtended();
            else if (fault == "idle") DisableExtended();
            else if (fault == "privacy") PrivacyOutput.Prepare();
            else if (fault == "status") error = Describe();
            else if (fault == "manual") { EnsureExtended(); connected = true; }
            else
            {
                var result = ConfigureDynamic(request, (stage, _) => {
                    stages.Add(stage);
                    if (fault == "last-moment" && stage == TabletDisplayStage.ApplyConfig) changed = true;
                });
                connected = VerifyTabletMode(result.Mode, Output);
                if (fault == "reconnect")
                {
                    DisableExtended();
                    if (active || attached || cloned) throw new Exception("Unexpected desktop after release");
                    connected &= VerifyTabletMode(ConfigureDynamic(request), Output);
                }
            }
        }
        catch (InvalidOperationException ex) { error = ex.Message; }
        bool success = angle != 0 || fault is "single" or "right" or "secondary" or "hidden" or "manual" or "three" or "lag" or "reconnect" or "cross-adapter";
        bool write = success || fault is "denied" or "external" or "after-id";
        bool validated = write || fault is "rejected" or "race" or "last-moment" or "swapped" or "before-id";
        var pass = connected == success && detaches == (write ? 1 : 0) && activations == (success ? 1 + releases : 0)
            && releases == (fault == "reconnect" ? 1 : 0)
            && detachChecks == (validated ? 1 : 0) && (fault != "status" || error == TabletDisplayClonedException.IdleHint)
            && rotations == (angle == 0 ? 0 : 1) && stages.Count <= 17
            && (fault == "manual" || !write || stages.Count(s => s == TabletDisplayStage.ApplyConfig) == (success ? 2 : 1))
            && (success ? error == "" && current.Orientation * 90 == angle && current.X == (fault is "right" or "secondary" ? 3200 : 1920) : error != "");
        return new { fault, connected, detaches, activations, rotations, error, pass };
    }
    public static object Exercise(string fault, int angle, bool cold)
    {
        catalog.Clear();
        scenario = fault;
        attached = !cold;
        active = attached && fault != "stale";
        current = new Mode { Width = 3096, Height = 2064, X = 1920, Bits = 32, Frequency = 60 };
        var portrait = angle == 90 || angle == 270;
        var request = new TabletDisplayRequest(portrait ? 2064 : 3096, portrait ? 3096 : 2064, 60, angle);
        activations = rotations = queries = activeQueries = scans = 0;
        var stages = new List<string>();
        string? error = null;
        TabletDisplayMode? selected = null;
        try
        {
            var result = ConfigureDynamic(request, (stage, _) => {
                stages.Add(stage.ToString());
                if (stage.ToString() == fault) active = false;
            });
            selected = result.Mode;
            if (result.Output != Output) throw new Exception("wrong capture target");
            if (!result.SupportedModes.SequenceEqual(new[] { selected })) throw new Exception("Unexpected mode list");
        }
        catch (InvalidOperationException ex) { error = ex.Message; }
        if (selected != null && selected != new TabletDisplayMode(request.Width, request.Height, 60, angle))
            throw new Exception("Unexpected negotiation");
        var reads = queries;
        var mode = new TabletDisplayMode(request.Width, request.Height, 60, angle);
        var verified = VerifyTabletMode(mode, Output);
        if (VerifyTabletMode(mode, Guid.NewGuid())) throw new Exception("another output with the same mode was accepted");
        var expectedRotations = angle != 0 && fault != "VerifyBeforeMode" && fault != "stale" ? 1 : 0;
        var success = fault is "ok" or "missing-child";
        var pass = (selected != null) == success && verified == success &&
            activations == (cold ? 1 : 0) && rotations == expectedRotations && scans == 2 &&
            stages.Count <= 17 && (selected == null || stages.TakeLast(3).SequenceEqual(new[] { "VerifyMode", "VerifyPath", "ReadOutput" }));
        return new { fault, angle, cold, accepted = selected != null, verified, activations, rotations, reads, activeQueries, scans, stages, error, pass };
    }
    public static object RefuseAmbiguous(string fault)
    {
        scenario = fault;
        attached = active = false;
        activations = rotations = scans = 0;
        string error = "";
        try { ConfigureDynamic(new TabletDisplayRequest(1920,1080,60,0), null); }
        catch (InvalidOperationException ex) { error = ex.Message; }
        var pass = error == "未检测到 MTT 虚拟副屏，请先安装或修复显示驱动。" && activations == 0 && rotations == 0 && scans == 0;
        return new { fault, error, activations, rotations, scans, pass };
    }
    public static object ExerciseCatalog(int angle, int hz, int sizes)
    {
        scenario = "ok";
        attached = active = true;
        activations = rotations = queries = scans = 0;
        current = new Mode { Width = 3096, Height = 2064, X = 1920, Bits = 32, Frequency = 60 };
        catalog.Clear();
        foreach (uint rate in new uint[] { 30, 60, 90, 120, 144, 165, 244 })
        {
            catalog.Add(current with { Frequency = rate });
            for (uint i = 1; i < sizes; i++)
                catalog.Add(current with { Width = 800 + i * 16, Height = 600, Frequency = rate });
        }
        var portrait = angle == 90 || angle == 270;
        var request = new TabletDisplayRequest(portrait ? 2064 : 3096, portrait ? 3096 : 2064, hz, angle);
        var result = ConfigureDynamic(request, null);
        var expected = new TabletDisplayMode(request.Width, request.Height, 60, angle);
        var choices = result.SupportedModes;
        var found = choices.Contains(expected);
        var listedSizes = choices.Select(m => (m.Width,m.Height)).Distinct().Count();
        var pass = result.Mode == (expected with { Degraded = hz != 60 }) && VerifyTabletMode(expected, Output) &&
            choices.All(m => !m.Degraded && m.Orientation == angle && m.RefreshRate <= 165) &&
            choices.Distinct().Count() == Math.Min(128, sizes * 6) && choices.Length <= 128 &&
            listedSizes == Math.Min(128, sizes) && found && scans == 2;
        return new { angle, hz, sizes, result.Mode, listed = choices.Length, listedSizes, found, scans, pass };
    }
    public static object ExerciseMemory(int angle, int mib, bool vmware, bool cold, bool lower)
    {
        scenario = vmware ? "vmware" : "physical";
        memoryBytes = mib == -1 ? null : mib * 1024 * 1024;
        attached = active = !cold;
        activations = rotations = queries = scans = 0;
        current = new Mode { Width = 3096, Height = 2064, X = 1920, Bits = 32, Frequency = 60 };
        catalog.Clear();
        catalog.Add(current);
        if (lower)
            foreach (var (w,h) in new (uint,uint)[] { (800,600), (1366,768), (1920,1080), (2560,1440) })
                catalog.Add(current with { Width = w, Height = h });
        bool portrait = angle is 90 or 270;
        bool limited = vmware && mib > 0 && mib <= 256;
        var request = new TabletDisplayRequest(portrait ? 2064 : 3096, portrait ? 3096 : 2064, 60, angle);
        var expected = limited ? new TabletDisplayMode(portrait ? 1080 : 1920, portrait ? 1920 : 1080, 60, angle)
            : new TabletDisplayMode(request.Width, request.Height, 60, angle);
        TabletDisplayNegotiation? result = null;
        try { result = ConfigureDynamic(request, null); }
        catch (InvalidOperationException ex) when (limited && !lower && ex.Message.Contains("显存不足")) { }
        var pass = limited && !lower ? result == null && activations == 0 && rotations == 0 && queries == 0
            : result?.Mode == (expected with { Degraded = limited }) && result.SupportedModes.Contains(expected)
                && result.SupportedModes.Length == (limited ? 3 : lower ? 5 : 1)
                && (!limited || result.SupportedModes.All(m => m.Width * m.Height <= 1920 * 1080))
                && VerifyTabletMode(expected, Output) && activations == (cold ? 1 : 0);
        if (lower)
        {
            var limit = TabletPixelLimit(FindTarget(false).Primary.Device);
            var preferred = FindPreferred(Tablet, limit);
            pass &= preferred.Width == (limited ? 1920u : 3096u) && preferred.Height == (limited ? 1080u : 2064u);
        }
        return new { angle, mib, vmware, cold, lower, mode = result?.Mode, listed = result?.SupportedModes.Length, activations, rotations, pass };
    }
    public static object ExerciseLimits(int angle, bool usable)
    {
        scenario = "ok";
        attached = active = true;
        activations = rotations = queries = scans = 0;
        current = new Mode { Width = 1920, Height = 1080, X = 1920, Bits = 32, Frequency = 60 };
        catalog.Clear();
        foreach (var (w, h) in new (uint,uint)[] { (1920,1279), (300,200), (8100,5400), (7500,5000) })
            catalog.Add(current with { Width = w, Height = h });
        if (usable) catalog.Add(current);
        bool portrait = angle is 90 or 270;
        var request = new TabletDisplayRequest(portrait ? 1280 : 1920, portrait ? 1920 : 1280, 60, angle);
        var expected = new TabletDisplayMode(portrait ? 1080 : 1920, portrait ? 1920 : 1080, 60, angle);
        TabletDisplayNegotiation? result = null;
        var stages = new List<string>();
        try { result = ConfigureDynamic(request, (stage, _) => stages.Add(stage.ToString())); }
        catch (InvalidOperationException) when (!usable && stages.Last() == "EnumerateModes") { }
        var pass = usable ? result?.Mode == (expected with { Degraded = true }) && result.SupportedModes.SequenceEqual(new[]{expected})
            : result == null && rotations == 0 && activations == 0;
        return new { angle, usable, mode = result?.Mode, listed = result?.SupportedModes.Length, rotations, stages, pass };
    }
}
'@
Add-Type -TypeDefinition @"
#nullable enable
using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
$display
$($records.Value -join "`n")
$stub
"@
$cases = foreach ($angle in 0,90,180,270) {
    foreach ($cold in $true,$false) {
        [StreamHub.Host.Display.DisplayController]::Exercise('ok',$angle,$cold)
        [StreamHub.Host.Display.DisplayController]::Exercise('missing-child',$angle,$cold)
        [StreamHub.Host.Display.DisplayController]::Exercise('SupportedModes',$angle,$cold)
        [StreamHub.Host.Display.DisplayController]::Exercise('VerifyMode',$angle,$cold)
        if ($angle) { [StreamHub.Host.Display.DisplayController]::Exercise('VerifyBeforeMode',$angle,$cold) }
    }
    [StreamHub.Host.Display.DisplayController]::Exercise('stale',$angle,$false)
}
foreach ($fault in 'wrong-source','wrong-target') {
    $cases += [StreamHub.Host.Display.DisplayController]::Exercise($fault,0,$false)
}
foreach ($fault in 'foreign','source','target','unavailable','shared','duplicate','two-adapters','instance','stale','query') {
    $cases += [StreamHub.Host.Display.DisplayController]::RefuseAmbiguous("missing-$fault")
}
$catalog = foreach ($angle in 0,90,180,270) {
    [StreamHub.Host.Display.DisplayController]::ExerciseCatalog($angle,60,6)
    [StreamHub.Host.Display.DisplayController]::ExerciseCatalog($angle,75,6)
    [StreamHub.Host.Display.DisplayController]::ExerciseCatalog($angle,75,22)
    [StreamHub.Host.Display.DisplayController]::ExerciseCatalog($angle,75,23)
    [StreamHub.Host.Display.DisplayController]::ExerciseCatalog($angle,75,129)
}
$limits = foreach ($angle in 0,90,180,270) {
    foreach ($usable in $true,$false) { [StreamHub.Host.Display.DisplayController]::ExerciseLimits($angle,$usable) }
}
$memory = foreach ($angle in 0,90,180,270) {
    foreach ($cold in $true,$false) {
        foreach ($mib in -1,0,128,256,512) {
            [StreamHub.Host.Display.DisplayController]::ExerciseMemory($angle,$mib,$true,$cold,$true)
        }
        [StreamHub.Host.Display.DisplayController]::ExerciseMemory($angle,256,$false,$cold,$true)
        [StreamHub.Host.Display.DisplayController]::ExerciseMemory($angle,256,$true,$cold,$false)
    }
}
$clones = foreach ($fault in 'single','portrait','inverted','left','hidden','right','secondary','three','manual','lag','cross-adapter','reconnect',
        'dry','idle','privacy','status',
        'unknown','ambiguous','no-panel','no-mode','virtual','wireless','unavailable','race','last-moment','swapped','before-id','after-id',
        'rejected','denied','external') {
    [StreamHub.Host.Display.DisplayController]::ExerciseClone($fault)
}
$all = $cases + $catalog + $limits + $memory + $clones
$failed = @($all | Where-Object { !$_.pass -or ($_.PSObject.Properties['activeQueries'] -and $_.activeQueries -eq 0) })
[ordered]@{ controller=(Get-FileHash "$dir\DisplayController.cs").Hash; test=(Get-FileHash $PSCommandPath).Hash
    importsReplaced=9; count=$all.Count; memory=$memory; failed=$failed.Count; cases=$cases; catalog=$catalog; limits=$limits; clones=$clones } |
    ConvertTo-Json -Depth 6 | Out-File "$dir\paths.json" -NoClobber -Encoding utf8
$cases | Format-Table fault,angle,cold,accepted,verified,activations,rotations,reads,scans,pass
$catalog | Format-Table angle,hz,sizes,listed,listedSizes,found,scans,pass
$limits | Format-Table angle,usable,listed,rotations,pass
$clones | Format-Table fault,connected,detaches,activations,rotations,pass
if ($failed.Count) { throw "$($failed.Count) / $($all.Count) mismatched display checks" }
"PASS $($cases.Count) display paths, $($catalog.Count) catalogs, $($limits.Count) limits, $($memory.Count) memory, $($clones.Count) clones; no native imports"
