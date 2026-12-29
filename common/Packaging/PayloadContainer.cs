using System.Buffers.Binary;
using System.IO.Compression;
using System.Reflection.PortableExecutable;
using System.Security.Cryptography;
using System.Text;
using SharpCompress.Archives.SevenZip;

namespace StreamHub.Packaging;

// Query the apphost section, not the resource bytes or an appended signature.
internal readonly record struct SetupBundle(long AssemblyOffset, int Size, int Compressed,
    long RuntimeOffset, int RuntimeLength)
{
    internal static SetupBundle Read(Stream file)
    {
        file.Position = 0;
        using var pe = new PEReader(file, PEStreamOptions.LeaveOpen);
        var sections = pe.PEHeaders.SectionHeaders;
        var data = sections.Where(s => s.Name == ".data").ToArray();
        if (data.Length != 1 || data[0].SizeOfRawData is < 40 or > 16 * 1024 * 1024 ||
            data[0].PointerToRawData < 0)
            throw new InvalidDataException("Invalid apphost section.");
        long imageEnd = sections.Max(s => (long)s.PointerToRawData + s.SizeOfRawData);
        file.Position = data[0].PointerToRawData;
        byte[] section = new byte[data[0].SizeOfRawData];
        file.ReadExactly(section);
        var marker = Convert.FromHexString("8B1202B96A612038727B930214D7A03213F5B9E6EFAE3318EE3B2DCE24B36AAE");
        int index = section.AsSpan().IndexOf(marker);
        if (index < 8 || section.AsSpan().LastIndexOf(marker) != index)
            throw new InvalidDataException("Bundle marker missing/ambiguous.");
        long header = BinaryPrimitives.ReadInt64LittleEndian(section.AsSpan(index - 8));
        if (header <= imageEnd || header > file.Length - 53)
            throw new InvalidDataException("Invalid bundle directory offset.");
        file.Position = header;
        using var reader = new BinaryReader(file, Encoding.UTF8, leaveOpen: true);
        string Name()
        {
            int length = reader.Read7BitEncodedInt();
            if (length is < 1 or > 1024) throw new InvalidDataException("Invalid bundle name.");
            byte[] bytes = new byte[length];
            file.ReadExactly(bytes);
            return Encoding.UTF8.GetString(bytes);
        }
        if (reader.ReadUInt32() != 6 || reader.ReadUInt32() != 0)
            throw new InvalidDataException("Unsupported bundle version.");
        int count = reader.ReadInt32();
        if (count is < 2 or > 10000) throw new InvalidDataException("Invalid bundle entry count.");
        Name(); // Bundle id, then deps/runtimeconfig locations and flags.
        file.Position += 40;
        long assembly = 0, runtime = 0, end = imageEnd;
        int size = 0, compressed = 0;
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        for (int i = 0; i < count; i++)
        {
            long offset = reader.ReadInt64(), raw = reader.ReadInt64(), packed = reader.ReadInt64();
            byte type = reader.ReadByte();
            string name = Name();
            long stored = packed == 0 ? raw : packed;
            if (!names.Add(name) || offset < end || raw is < 1 or > 1024 * 1024 * 1024 ||
                packed < 0 || packed > raw || stored > header - offset)
                throw new InvalidDataException("Invalid bundle entry.");
            if (i == 0)
            {
                if (type != 1 || name is not ("InPalm.Setup.dll" or "串流中心安装.dll"))
                    throw new InvalidDataException("Installer assembly missing.");
                assembly = offset;
                size = (int)raw;
                compressed = (int)packed;
            }
            else if (i == 1) runtime = offset;
            else if (offset != end) throw new InvalidDataException("Discontinuous runtime.");
            end = offset + stored;
        }
        if (end != header || end - runtime > PayloadContainer.PrefixLimit)
            throw new InvalidDataException("Invalid runtime bounds.");
        return new(assembly, size, compressed, runtime, (int)(end - runtime));
    }
}

// Keep the validated ZIP layout inside an LZMA2 envelope. The temporary ZIP is
// seekable and deleted on close, including when decoding or validation fails.
public sealed class PayloadContainer : IDisposable
{
    public const string EntryName = "payload.zip";
    public const string ReferenceEntry = "payload.refs1";
    public const string SharedEntry = "payload.refs2";
    public const int ReferenceLimit = 4096;
    public const int PrefixLimit = 256 * 1024 * 1024;
    private const long MaximumExpandedBytes = 4L * 1024 * 1024 * 1024;
    private readonly FileStream? _expanded;
    public ZipArchive Archive { get; }

    private PayloadContainer(ZipArchive archive, FileStream? expanded)
    { Archive = archive; _expanded = expanded; }

    public static PayloadContainer Open(Stream input, Stream? installer = null)
    {
        if (!input.CanSeek) throw new InvalidDataException("Payload must be seekable.");
        input.Position = 0;
        Span<byte> signature = stackalloc byte[6];
        input.ReadExactly(signature);
        input.Position = 0;
        if (!signature.SequenceEqual(new byte[] { 0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c }))
            return new(new ZipArchive(input, ZipArchiveMode.Read, leaveOpen: true), null);

        using var compressed = SevenZipArchive.OpenArchive(input);
        var entries = compressed.Entries.ToArray();
        if (entries.Length != 1 || entries[0].Key is not (EntryName or ReferenceEntry or SharedEntry) || entries[0].IsDirectory ||
            entries[0].IsEncrypted || entries[0].Size is <= 0 or > MaximumExpandedBytes)
            throw new InvalidDataException("Invalid LZMA2 payload envelope.");
        var expanded = new FileStream(Path.Combine(Path.GetTempPath(), Path.GetRandomFileName()),
            FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None, 128 * 1024,
            FileOptions.DeleteOnClose);
        try
        {
            using var source = entries[0].OpenEntryStream();
            Expand(source, entries[0].Size, expanded, entries[0].Key != EntryName,
                entries[0].Key == SharedEntry ? installer ?? throw new InvalidDataException("Installer required.") : null);
            expanded.Position = 0;
            return new(new ZipArchive(expanded, ZipArchiveMode.Read, leaveOpen: true), expanded);
        }
        catch { expanded.Dispose(); throw; }
    }

    // refs1: SHA-256 of the ZIP, number of runs, then (target, source, length)
    // and the literal gap before each run. All integers are little-endian Int32.
    // refs2 adds the runtime digest after the count. Negative sources use ~offset
    // into this installer's runtime; local runs still cannot reference one another.
    private static void Expand(Stream source, long size, FileStream output, bool references, Stream? installer)
    {
        byte[] buffer = new byte[128 * 1024];
        using var hash = references ? IncrementalHash.CreateHash(HashAlgorithmName.SHA256) : null;
        void Copy(Stream input, long length, long offset = 0)
        {
            while (length > 0)
            {
                int n = (int)Math.Min(length, buffer.Length);
                long end = output.Position;
                if (input == output) output.Position = offset;
                input.ReadExactly(buffer, 0, n);
                if (input == output) output.Position = end;
                output.Write(buffer, 0, n);
                hash?.AppendData(buffer, 0, n);
                length -= n;
                offset += n;
            }
        }

        Span<byte> expected = stackalloc byte[32];
        if (references)
        {
            source.ReadExactly(expected);
            using var reader = new BinaryReader(source, System.Text.Encoding.UTF8, leaveOpen: true);
            int runs = reader.ReadInt32();
            if (runs is < 1 or > ReferenceLimit) throw new InvalidDataException("Invalid run count.");
            size -= 36 + runs * 12;
            SetupBundle bundle = default;
            if (installer != null)
            {
                bundle = SetupBundle.Read(installer);
                Span<byte> digest = stackalloc byte[32];
                source.ReadExactly(digest);
                size -= digest.Length;
                installer.Position = bundle.RuntimeOffset;
                using var runtimeHash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                for (int left = bundle.RuntimeLength; left > 0; )
                {
                    int n = Math.Min(buffer.Length, left);
                    installer.ReadExactly(buffer, 0, n);
                    runtimeHash.AppendData(buffer, 0, n);
                    left -= n;
                }
                if (!digest.SequenceEqual(runtimeHash.GetHashAndReset()))
                    throw new InvalidDataException("Installer runtime differs.");
            }
            int firstLocal = -1;
            bool usedRuntime = false;
            for (int i = 0; i < runs; i++)
            {
                int target = reader.ReadInt32(), from = reader.ReadInt32(), length = reader.ReadInt32();
                bool shared = from < 0;
                if (!shared && firstLocal < 0) firstLocal = target;
                int offset = shared ? ~from : from;
                int limit = shared ? bundle.RuntimeLength : firstLocal;
                long gap = target - output.Position;
                if (shared && installer == null || gap < 0 || gap > size || length <= 0 || (long)offset + length > limit ||
                    (long)target + length > PrefixLimit || output.Position + size + length > MaximumExpandedBytes)
                    throw new InvalidDataException("Invalid payload reference.");
                Copy(source, gap);
                size -= gap;
                if (shared)
                {
                    installer!.Position = bundle.RuntimeOffset + offset;
                    Copy(installer, length);
                    usedRuntime = true;
                }
                else Copy(output, length, offset);
            }
            if (installer != null && !usedRuntime) throw new InvalidDataException("Missing runtime references.");
        }
        Copy(source, size);
        if (source.ReadByte() != -1) throw new InvalidDataException("Payload exceeds declared size.");
        if (hash != null && !expected.SequenceEqual(hash.GetHashAndReset()))
            throw new InvalidDataException("Reconstructed ZIP checksum differs.");
    }

    public void Dispose()
    {
        try { Archive.Dispose(); }
        finally { _expanded?.Dispose(); }
    }
}
