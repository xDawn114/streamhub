using System.IO.Compression;
using System.Security.Cryptography;
using System.Text.Json;
using System.Diagnostics;
using StreamHub.Packaging;

if (args.Length is < 1 or > 2) throw new ArgumentException("artifact-root [7z.exe]");
var root = Path.GetFullPath(args[0]);
Directory.CreateDirectory(root);
int checks = 0;
void Check(bool ok, string label) { if (!ok) throw new Exception(label); checks++; Console.WriteLine("PASS " + label); }
void Reject(Action action, string label)
{
    try { action(); throw new Exception("Expected rejection: " + label); }
    catch (Exception error) when (error is IOException or InvalidDataException or JsonException or InvalidOperationException or KeyNotFoundException) { Check(true, label); }
}
void Inspect(string path) { using var input = File.OpenRead(path); using var container = PayloadContainer.Open(input); PayloadArchive.Open(container.Archive).VerifyFiles(); }
string Fixture(string name, Action<ZipArchive> mutate)
{
    var path = Path.Combine(root, name + ".zip"); File.Copy(Path.Combine(root, "dedup.zip"), path);
    using (var zip = ZipFile.Open(path, ZipArchiveMode.Update)) mutate(zip);
    return path;
}
void TextEntry(ZipArchive zip, string path, string text)
{
    zip.GetEntry(path)?.Delete(); using var writer = new StreamWriter(zip.CreateEntry(path).Open()); writer.Write(text);
}
const string remote = "components/streaming/remote/";
const string tablet = "components/streaming/tablet/";
var stage = Path.Combine(root, "stage"); Directory.CreateDirectory(stage);
var bytes = new byte[128 * 1024]; RandomNumberGenerator.Fill(bytes);
foreach (var profile in new[] { remote, tablet })
{
    var directory = Path.Combine(stage, profile); Directory.CreateDirectory(directory);
    File.WriteAllBytes(Path.Combine(directory, "sunshine.exe"), bytes);
    File.WriteAllText(Path.Combine(directory, "display_device.state"), "profile-specific-state");
    File.WriteAllText(Path.Combine(directory, "sunshine.conf"), "profile-specific-config");
}
var bundles = new[] { "InPalm.exe", "service/InPalm.Service.exe", "InPalm.Uninstall.exe" };
Directory.CreateDirectory(Path.Combine(stage, "service"));
foreach (var bundle in bundles) File.WriteAllBytes(Path.Combine(stage, bundle), bytes);
var manifest = Directory.EnumerateFiles(stage, "*", SearchOption.AllDirectories).Select(p => new
{ path = Path.GetRelativePath(stage, p).Replace('\\', '/'), size = new FileInfo(p).Length, sha256 = Convert.ToHexString(SHA256.HashData(File.ReadAllBytes(p))) }).ToArray();
File.WriteAllText(Path.Combine(stage, PayloadArchive.ManifestName), JsonSerializer.Serialize(new { version = "fixture", files = manifest }));
var dedup = Path.Combine(root, "dedup.zip"); var legacy = Path.Combine(root, "legacy.zip");
var packed = PayloadArchive.Create(stage, dedup); PayloadArchive.Create(stage, legacy, false);
Check(packed.Aliases == 1 && packed.OmittedBytes == bytes.Length, "only immutable mirrored engine omitted; config and state remain physical");
Inspect(dedup); Inspect(legacy); Check(true, "legacy and deduplicated archives both verify");
Check(new FileInfo(dedup).Length < new FileInfo(legacy).Length - bytes.Length / 2, "compressed archive actually gets smaller");
if (args.Length == 2)
{
    string Envelope(string name, string inner, string entry = PayloadContainer.EntryName)
    {
        var folder = Path.Combine(root, name); Directory.CreateDirectory(folder);
        File.Copy(inner, Path.Combine(folder, entry));
        var output = Path.Combine(root, name + ".7z");
        var start = new ProcessStartInfo(args[1]) { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = folder };
        foreach (var argument in new[] { "a", "-t7z", "-m0=LZMA2", "-bso0", "-bsp0", output, entry }) start.ArgumentList.Add(argument);
        using var process = Process.Start(start)!; process.WaitForExit();
        if (process.ExitCode != 0) throw new IOException("Fixture compression failed.");
        return output;
    }
    var stored = Path.Combine(root, "stored.zip");
    PayloadArchive.Create(stage, stored, compression: CompressionLevel.NoCompression);
    using (var zip = ZipFile.OpenRead(stored))
        Check(zip.Entries.Take(bundles.Length).Select(e => e.FullName).SequenceEqual(bundles),
            "solid input keeps host, service and uninstaller adjacent for runtime reuse");
    var solid = Envelope("solid", stored);
    using (var input = File.OpenRead(solid))
    using (var container = PayloadContainer.Open(input))
    {
        var payload = PayloadArchive.Open(container.Archive); payload.VerifyFiles();
        var expanded = Path.Combine(root, "solid-expanded"); payload.Extract(expanded);
        foreach (var file in manifest)
            Check(File.ReadAllBytes(Path.Combine(expanded, file.path)).SequenceEqual(File.ReadAllBytes(Path.Combine(stage, file.path))), "LZMA2 bytes match: " + file.path);
        Check(payload.AliasCount == packed.Aliases, "LZMA2 retains engine alias validation");
    }
    var damaged = Envelope("solid-tamper", Fixture("solid-tamper-inner", z => TextEntry(z, "unexpected.exe", "x")));
    Reject(() => Inspect(damaged), "LZMA2 does not bypass inner manifest validation");
    var raw = File.ReadAllBytes(stored);
    int first = raw.AsSpan().IndexOf(bytes);
    int second = raw.AsSpan(first + bytes.Length).IndexOf(bytes) + first + bytes.Length;
    int third = raw.AsSpan(second + bytes.Length).IndexOf(bytes) + second + bytes.Length;
    string Referenced(string name, int from, int length, bool corrupt = false)
    {
        var inner = Path.Combine(root, name + ".bin");
        using (var w = new BinaryWriter(File.Create(inner)))
        {
            var digest = SHA256.HashData(raw);
            if (corrupt) digest[0] ^= 1;
            w.Write(digest); w.Write(2);
            w.Write(second); w.Write(first); w.Write(bytes.Length);
            w.Write(raw, 0, second);
            w.Write(third); w.Write(from); w.Write(length);
            w.Write(raw, second + bytes.Length, third - second - bytes.Length);
            w.Write(raw, third + bytes.Length, raw.Length - third - bytes.Length);
        }
        return Envelope(name, inner, PayloadContainer.ReferenceEntry);
    }
    Inspect(Referenced("refs", first, bytes.Length));
    Check(true, "multiple references reconstruct the checked ZIP");
    Reject(() => Inspect(Referenced("refs-chain", second, bytes.Length)), "reference chains rejected even with identical bytes");
    Reject(() => Inspect(Referenced("refs-future", third, bytes.Length)), "forward reference rejected");
    Reject(() => Inspect(Referenced("refs-overflow", first, int.MaxValue)), "overflowing range rejected");
    Reject(() => Inspect(Referenced("refs-hash", first, bytes.Length, true)), "wrong reconstructed ZIP hash rejected");
    // Use this test assembly only as a PE header. No loader or unsigned executable is invoked.
    var header = File.ReadAllBytes(typeof(PayloadContainer).Assembly.Location);
    int sectionOffset = header.AsSpan().IndexOf(".rsrc\0\0\0"u8);
    if (sectionOffset < 0) throw new Exception("Test PE missing resource section");
    ".data"u8.CopyTo(header.AsSpan(sectionOffset));
    int descriptor = BitConverter.ToInt32(header, sectionOffset + 20);
    var marker = Convert.FromHexString("8B1202B96A612038727B930214D7A03213F5B9E6EFAE3318EE3B2DCE24B36AAE");
    int runtime = header.Length + 1;
    int directory = runtime + bytes.Length;
    marker.CopyTo(header, descriptor + 8);
    BitConverter.GetBytes((long)directory).CopyTo(header, descriptor);
    byte[] Template()
    {
        using var stream = new MemoryStream();
        using var w = new BinaryWriter(stream);
        w.Write(header); w.Write((byte)0); w.Write(bytes);
        w.Write(6); w.Write(0); w.Write(2); w.Write("test"); w.Write(new byte[40]);
        w.Write((long)header.Length); w.Write(1L); w.Write(0L); w.Write((byte)1); w.Write("InPalm.Setup.dll");
        w.Write((long)runtime); w.Write((long)bytes.Length); w.Write(0L); w.Write((byte)1); w.Write("runtime.dll");
        w.Write(marker); // Ignore duplicate signatures outside the apphost, including overlay bytes.
        return stream.ToArray();
    }
    string Shared(string name, int offset = 0, int? local = null, bool altered = false)
    {
        var inner = Path.Combine(root, name + ".bin");
        using (var w = new BinaryWriter(File.Create(inner)))
        {
            var digest = SHA256.HashData(raw);
            if (altered) digest[0] ^= 1;
            w.Write(digest); w.Write(3); w.Write(SHA256.HashData(bytes));
            w.Write(first); w.Write(~offset); w.Write(bytes.Length);
            w.Write(raw, 0, first);
            w.Write(second); w.Write(first); w.Write(bytes.Length);
            w.Write(raw, first + bytes.Length, second - first - bytes.Length);
            w.Write(third); w.Write(local ?? first); w.Write(bytes.Length);
            w.Write(raw, second + bytes.Length, third - second - bytes.Length);
            w.Write(raw, third + bytes.Length, raw.Length - third - bytes.Length);
        }
        return Envelope(name, inner, PayloadContainer.SharedEntry);
    }
    void InspectShared(string path, Action<byte[]>? mutate = null)
    {
        byte[] file = Template();
        mutate?.Invoke(file);
        using var installer = new MemoryStream(file, writable: false);
        using var payload = File.OpenRead(path);
        using var decoded = PayloadContainer.Open(payload, installer);
        PayloadArchive.Open(decoded.Archive).VerifyFiles();
    }
    var shared = Shared("shared");
    InspectShared(shared);
    Check(true, "shared runtime plus two local references and overlay");
    Reject(() => Inspect(shared), "shared decoder requires the installer");
    Reject(() => InspectShared(shared, b => b[runtime] ^= 1), "changed runtime rejected");
    Reject(() => InspectShared(shared, b => b[directory]++), "unexpected bundle version rejected");
    Reject(() => InspectShared(shared, b => b[descriptor + 8] ^= 1), "missing native signature rejected");
    Reject(() => InspectShared(shared, b => marker.CopyTo(b, descriptor + 64)), "ambiguous native signature rejected");
    Reject(() => InspectShared(shared, b => BitConverter.GetBytes(long.MaxValue).CopyTo(b, descriptor)), "invalid header offset rejected");
    Reject(() => InspectShared(Shared("shared-overrun", 1)), "runtime overrun rejected");
    Reject(() => InspectShared(Shared("shared-overflow", int.MaxValue)), "runtime offset overflow rejected");
    Reject(() => InspectShared(Shared("shared-chain", local: second)), "local chaining rejected after shared reference");
    Reject(() => InspectShared(Shared("shared-hash", altered: true)), "incorrect final digest rejected");
    Reject(() => Inspect(Referenced("refs-negative", -1, bytes.Length)), "original format rejects shared sources");
    var truncated = Path.Combine(root, "truncated.7z");
    var compressed = File.ReadAllBytes(solid); File.WriteAllBytes(truncated, compressed[..^20]);
    try { Inspect(truncated); throw new Exception("Truncated archive accepted."); }
    catch (Exception error) when (error is IOException or InvalidOperationException or ArgumentException or SharpCompress.Common.ArchiveException) { Check(true, "truncated LZMA2 rejected"); }
}
using (var zip = ZipFile.OpenRead(dedup))
{
    var payload = PayloadArchive.Open(zip); var expanded = Path.Combine(root, "expanded"); payload.Extract(expanded);
    Check(Directory.EnumerateFiles(expanded, "*", SearchOption.AllDirectories).Count() == manifest.Length + 1, "map is packaging-only; installed file set unchanged");
    foreach (var file in manifest) Check(File.ReadAllBytes(Path.Combine(expanded, file.path)).SequenceEqual(File.ReadAllBytes(Path.Combine(stage, file.path))), "expanded bytes match: " + file.path);
    File.WriteAllText(Path.Combine(expanded, tablet, "sunshine.exe"), "changed");
    Check(File.ReadAllBytes(Path.Combine(expanded, remote, "sunshine.exe")).SequenceEqual(bytes), "editing tablet engine does not change remote engine");
    Reject(() => payload.Extract(expanded), "existing destination cannot be overwritten");
}
Reject(() => Inspect(Fixture("zip-slip", z => TextEntry(z, "../outside", "x"))), "ZIP path traversal rejected");
Reject(() => Inspect(Fixture("duplicate", z => { using var w = new StreamWriter(z.CreateEntry(remote.ToUpperInvariant() + "SUNSHINE.EXE").Open()); w.Write("x"); })), "case-insensitive duplicate entry rejected");
Reject(() => Inspect(Fixture("missing-source", z => z.GetEntry(remote + "sunshine.exe")!.Delete())), "missing alias source rejected");
Reject(() => Inspect(Fixture("tamper", z => { using var w = z.GetEntry(remote + "sunshine.exe")!.Open(); w.Write(new byte[bytes.Length]); })), "same-size source tampering rejected");
Reject(() => Inspect(Fixture("unlisted", z => TextEntry(z, "unexpected.exe", "x"))), "unlisted payload file rejected");
Reject(() => Inspect(Fixture("outside-alias", z => TextEntry(z, PayloadArchive.MapName, JsonSerializer.Serialize(new { format = 1, aliases = new[] { new { target = "../escape", source = remote + "sunshine.exe" } } })))), "alias traversal rejected");
Reject(() => Inspect(Fixture("mutable-alias", z => { z.GetEntry(tablet + "display_device.state")!.Delete(); TextEntry(z, PayloadArchive.MapName, JsonSerializer.Serialize(new { format = 1, aliases = new[] { new { target = tablet + "display_device.state", source = remote + "display_device.state" } } })); })), "mutable display-state alias rejected");
Reject(() => Inspect(Fixture("cycle", z => TextEntry(z, PayloadArchive.MapName, JsonSerializer.Serialize(new { format = 1, aliases = new[] { new { target = tablet + "sunshine.exe", source = tablet + "sunshine.exe" } } })))), "alias chains/cycles rejected");
Reject(() => Inspect(Fixture("symlink", z => z.GetEntry(remote + "sunshine.exe")!.ExternalAttributes = unchecked((int)0xA1FF0000))), "symbolic ZIP entry rejected");
foreach (var name in new[] { "/absolute", "C:/absolute", "folder/CON", "a./b", "folder/x:stream", "a//b" })
    Reject(() => PayloadArchive.ValidatePath(name), "unsafe Windows path rejected: " + name);
File.WriteAllText(Path.Combine(stage, "unlisted.tmp"), "unexpected");
Reject(() => PayloadArchive.Create(stage, Path.Combine(root, "unlisted-stage.zip")), "packager refuses unlisted staged files instead of silently discarding them");
File.Delete(Path.Combine(stage, "unlisted.tmp"));
File.WriteAllText(Path.Combine(stage, tablet, "sunshine.exe"), "different");
Reject(() => PayloadArchive.Create(stage, Path.Combine(root, "stale.zip")), "packager checks omitted bytes against manifest before deduplication");
Console.WriteLine($"PASS {checks} payload checks");
