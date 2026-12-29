using System.Buffers.Binary;
using System.IO.Compression;
using System.Security.Cryptography;
using StreamHub.Packaging;

// Both the service and uninstaller share long runs with the host beyond the solid dictionary.
// The uninstaller also supplies the runtime layout checked in the final single-file installer.
public static class BundleReferences
{
    public static string Prepare(string path)
    {
        using var input = File.OpenRead(path);
        using var zip = new ZipArchive(input, ZipArchiveMode.Read, leaveOpen: true);
        var entries = zip.Entries.Take(3).ToArray();
        if (!entries.Select(e => e.FullName).SequenceEqual(new[] { "InPalm.exe", "service/InPalm.Service.exe", "InPalm.Uninstall.exe" }))
            return PayloadContainer.EntryName;
        // Sizes only bound the search; ZIP headers and everything outside
        // matched runs are ordinary literal bytes, including the entire tail.
        long limit = entries.Sum(e => e.CompressedLength);
        if (limit > PayloadContainer.PrefixLimit) return PayloadContainer.EntryName;
        int first = (int)entries[0].CompressedLength;
        byte[] data = new byte[(int)limit];
        input.Position = 0;
        input.ReadExactly(data);
        var runs = new List<(int Target, int From, int Length)>();
        var anchors = Index(data.AsSpan(0, first));
        Match(data.AsSpan(0, first), first, data.Length, false);

        // Only replace gaps not already covered by host references. The donor is
        // read from the validated ZIP, not from a second copy in the build tree.
        var uninstaller = entries[2];
        if (uninstaller.Length != uninstaller.CompressedLength)
            throw new InvalidDataException("Expected a stored uninstaller.");
        byte[] template = new byte[(int)uninstaller.Length];
        using (var member = uninstaller.Open()) member.ReadExactly(template);
        using var file = new MemoryStream(template, writable: false);
        var layout = SetupBundle.Read(file);
        var runtime = template.AsSpan((int)layout.RuntimeOffset, layout.RuntimeLength);
        anchors = Index(runtime);
        int gap = 0;
        int localCount = runs.Count;
        for (int i = 0; i < localCount; i++)
        {
            var run = runs[i];
            Match(runtime, gap, run.Target, true);
            gap = run.Target + run.Length;
        }
        Match(runtime, gap, data.Length, true);
        if (runs.Count == 0) return PayloadContainer.EntryName;
        bool shared = runs.Count > localCount;
        runs.Sort((a, b) => a.Target.CompareTo(b.Target));
        string entry = shared ? PayloadContainer.SharedEntry : PayloadContainer.ReferenceEntry;
        string destination = Path.Combine(Path.GetDirectoryName(path)!, entry);
        using var output = new FileStream(destination, FileMode.CreateNew, FileAccess.Write);
        using var writer = new BinaryWriter(output);
        input.Position = 0;
        writer.Write(SHA256.HashData(input));
        writer.Write(runs.Count);
        if (shared) writer.Write(SHA256.HashData(runtime));
        int cursor = 0;
        foreach (var run in runs)
        {
            writer.Write(run.Target);
            writer.Write(run.From);
            writer.Write(run.Length);
            writer.Write(data, cursor, run.Target - cursor);
            cursor = run.Target + run.Length;
        }
        input.Position = cursor;
        input.CopyTo(output);
        Console.WriteLine($"Bundle references: {runs.Count} runs, {runs.Sum(r => r.Length)} bytes.");
        Console.WriteLine($"Installer runtime: {runs.Count - localCount} runs, {runs.Where(r => r.From < 0).Sum(r => r.Length)} bytes.");
        return entry;

        void Match(ReadOnlySpan<byte> dictionary, int start, int stop, bool installer)
        {
            var prefix = data.AsSpan(0, stop);
            int end = start;
            for (int pos = start; runs.Count < PayloadContainer.ReferenceLimit && NextAnchor(prefix, ref pos, out ulong key); pos++)
            {
                if (!anchors.TryGetValue(key, out int from)) continue;
                int length = dictionary[from..].CommonPrefixLength(prefix[pos..]);
                if (length < 4096) continue;
                int back = 0;
                while (back < from && pos - back > end && dictionary[from - back - 1] == data[pos - back - 1]) back++;
                runs.Add((pos - back, installer ? ~(from - back) : from - back, length + back));
                end = pos + length;
                pos = end - 1;
            }
        }
    }

    private static Dictionary<ulong, int> Index(ReadOnlySpan<byte> data)
    {
        var anchors = new Dictionary<ulong, int>();
        for (int i = 0; anchors.Count < 131072 && NextAnchor(data, ref i, out ulong key); i++)
            anchors.TryAdd(key, i);
        return anchors;
    }

    // Sample roughly once per 4 KiB. A key alone never authorizes a copy.
    private static bool NextAnchor(ReadOnlySpan<byte> data, ref int pos, out ulong key)
    {
        while (pos <= data.Length - 8)
        {
            int next = data[pos..].IndexOf((byte)0xB7);
            if (next < 0 || (pos += next) > data.Length - 8) break;
            key = BinaryPrimitives.ReadUInt64LittleEndian(data[pos..]);
            if ((key & 0xF00) == 0x500) return true;
            pos++;
        }
        key = 0;
        return false;
    }
}
