using System.Buffers.Binary;
using System.Reflection;
using System.Runtime.ExceptionServices;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Text.Json;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using StreamHub.Host.Runtime;

internal static class PasteChecks
{
    private static readonly Type Agent = typeof(FileTransferVault).Assembly.GetType("StreamHub.Host.Runtime.FileShortcutAgent")!;
    private static object? Call(string name, params object[] args) =>
        Agent.GetMethod(name, BindingFlags.Static | BindingFlags.NonPublic)!.Invoke(null, args);

    public static void Run(string root, Action<bool, string> check)
    {
        ExceptionDispatchInfo? failure = null;
        var thread = new Thread(() =>
        {
            try { Images(root, check); CameraImages(root, check); Editors(check); Delivery(root, check); WebDelivery(root, check); PathActions(root, check); }
            catch (Exception error) { failure = ExceptionDispatchInfo.Capture(error); }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        thread.Join();
        failure?.Throw();
    }

    private static bool Rejected(Action action, bool manual = false, string? contains = null, bool unavailable = false)
    {
        try { action(); return false; }
        catch (Exception ex) when (ex.GetBaseException().GetType().Name == "Rejected")
        {
            var error = ex.GetBaseException();
            var report = (FileShortcutReport)error.GetType().GetProperty("Report")!.GetValue(error)!;
            return report.Error is { Length: > 0 } && (contains == null || report.Error.Contains(contains)) &&
                report.CanCopyImage == manual && report.PasteUnavailable == unavailable;
        }
    }

    // Construct only an in-memory WPF data object. These checks must never read or write the system clipboard.
    private static void Images(string root, Action<bool, string> check)
    {
        DataObject Data(string file) => (DataObject)Call("ClipboardData", file)!;
        var pixels = new byte[] { 15, 28, 45, 255, 90, 112, 123, 255 };
        var source = BitmapSource.Create(2, 1, 96, 96, PixelFormats.Bgra32, null, pixels, 8);
        byte[] Raster(BitmapSource image)
        {
            var result = new byte[8];
            new FormatConvertedBitmap(image, PixelFormats.Bgra32, null, 0).CopyPixels(result, 8, 0);
            return result;
        }
        void Verify(string extension, BitmapEncoder encoder)
        {
            string path = Path.Combine(root, "样例" + extension);
            encoder.Frames.Add(BitmapFrame.Create(source));
            using (var output = File.Create(path)) encoder.Save(output);
            var data = Data(path);
            check(data.GetDataPresent("PNG", false) && data.GetDataPresent(DataFormats.Bitmap, false) &&
                !data.GetDataPresent(DataFormats.FileDrop) && !data.GetDataPresent(DataFormats.UnicodeText),
                extension + " produces explicit PNG and Bitmap, not a file list or text");
            var bitmap = (BitmapSource)data.GetData(DataFormats.Bitmap, false);
            var png = (MemoryStream)data.GetData("PNG", false);
            check(png.Position == 0 && png.ToArray().AsSpan(0, 8).SequenceEqual(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }),
                extension + " exports a PNG stream with the correct signature");
            var decoded = new PngBitmapDecoder(png, BitmapCreateOptions.None, BitmapCacheOption.OnLoad).Frames.Single();
            check(bitmap.PixelWidth == 2 && bitmap.PixelHeight == 1 && decoded.PixelWidth == 2 && decoded.PixelHeight == 1 &&
                Raster(bitmap).SequenceEqual(Raster(decoded)) && (encoder is JpegBitmapEncoder || Raster(bitmap).SequenceEqual(pixels)),
                extension + " PNG and Bitmap have the same decoded pixels");
            check(NativeFormat(data, "PNG", TYMED.TYMED_HGLOBAL) && NativeFormat(data, DataFormats.Bitmap, TYMED.TYMED_GDI) &&
                NativeFormat(data, "PNG", TYMED.TYMED_HGLOBAL), extension + " renders PNG bytes and a bitmap handle to native OLE consumers");
        }
        Verify(".PNG", new PngBitmapEncoder());
        Verify(".jpeg", new JpegBitmapEncoder());
        Verify(".bmp", new BmpBitmapEncoder());

        // Mimic a consumer holding rendered storage after the producer releases its stream.
        var sourceData = Data(Path.Combine(root, "样例.PNG"));
        var stream = (MemoryStream)sourceData.GetData("PNG", false);
        var expected = stream.ToArray();
        var pngStorage = Render(sourceData, "PNG", TYMED.TYMED_HGLOBAL);
        try
        {
            var bitmapStorage = Render(sourceData, DataFormats.Bitmap, TYMED.TYMED_GDI);
            try
            {
                Array.Clear(stream.GetBuffer());
                stream.Dispose();
                if (GlobalSize(pngStorage.unionmember) < (nuint)expected.Length) throw new Exception("Truncated PNG storage");
                var pointer = GlobalLock(pngStorage.unionmember);
                if (pointer == 0) throw new Exception("PNG storage unavailable");
                var bytes = new byte[expected.Length];
                try { Marshal.Copy(pointer, bytes, 0, bytes.Length); }
                finally { GlobalUnlock(pngStorage.unionmember); }
                check(bytes.SequenceEqual(expected), "native PNG bytes survive clearing and disposing the source stream");
                var bitmap = System.Windows.Interop.Imaging.CreateBitmapSourceFromHBitmap(bitmapStorage.unionmember, 0,
                    Int32Rect.Empty, BitmapSizeOptions.FromEmptyOptions());
                check(Raster(bitmap).SequenceEqual(pixels), "rendered HBITMAP retains the expected pixels independently of the source stream");
            }
            finally { ReleaseStgMedium(ref bitmapStorage); }
        }
        finally { ReleaseStgMedium(ref pngStorage); }

        string other = Path.Combine(root, "plain.txt");
        File.WriteAllText(other, "fixture");
        var drop = Data(other);
        check(drop.GetFormats(false).SequenceEqual([DataFormats.FileDrop]) && ((string[])drop.GetData(DataFormats.FileDrop, false)).Single() == other,
            "non-image only exposes the published file drop");
        Call("CheckDimensions", 4000, 4000);
        Call("CheckDimensions", 8192, 1);
        check(Rejected(() => Call("CheckDimensions", 4001, 4000)) && Rejected(() => Call("CheckDimensions", 8193, 1)) &&
            Rejected(() => Call("CheckDimensions", 1, 0)) && Rejected(() => Call("CheckDimensions", int.MaxValue, int.MaxValue)),
            "image dimensions enforce both the edge and 16 million pixel limits");
        var invalid = Path.Combine(root, "invalid.png");
        void Invalid(byte[] bytes, string label)
        {
            File.WriteAllBytes(invalid, bytes);
            check(Rejected(() => Data(invalid)), label);
        }
        Invalid([], "empty image is rejected");
        Invalid(File.ReadAllBytes(Path.Combine(root, "样例.bmp")), "wrong image signature never falls back to FileDrop");
        var valid = File.ReadAllBytes(Path.Combine(root, "样例.PNG"));
        Invalid(valid[..24], "truncated image cannot publish any data");
        BinaryPrimitives.WriteInt32BigEndian(valid.AsSpan(16), 4096);
        BinaryPrimitives.WriteInt32BigEndian(valid.AsSpan(20), 4096);
        Invalid(valid, "oversized PNG header rejected before decoding");
        using (var file = File.Create(invalid)) file.SetLength(16 * 1024 * 1024 + 1);
        check(Rejected(() => Data(invalid)), "compressed image byte limit enforced");
    }

    private static void CameraImages(string root, Action<bool, string> check)
    {
        // The sensor stores 012 / 345. The orientation tag, not the JPEG bitstream, changes between shots.
        var sensor = BitmapSource.Create(3, 2, 96, 96, PixelFormats.Gray8, null, new byte[] { 20, 60, 100, 140, 180, 220 }, 3);
        string[] layout = ["012345", "210543", "543210", "345012", "031425", "304152", "524130", "251403", "012345"];
        var failures = new List<int>();
        for (ushort orientation = 1; orientation <= layout.Length; orientation++)
        {
            var path = Path.Combine(root, $"camera-{orientation}.jpg");
            var metadata = new BitmapMetadata("jpg");
            metadata.SetQuery("/app1/ifd/{ushort=274}", orientation);
            metadata.SetQuery("/app1/ifd/{ushort=271}", "PrivateCameraModel");
            var encoder = new JpegBitmapEncoder { QualityLevel = 100 };
            encoder.Frames.Add(BitmapFrame.Create(sensor, null, metadata, null));
            using (var output = File.Create(path)) encoder.Save(output);
            var original = File.ReadAllBytes(path);
            var jpeg = new JpegBitmapDecoder(new MemoryStream(original), BitmapCreateOptions.None, BitmapCacheOption.OnLoad).Frames.Single();
            var tags = (BitmapMetadata)jpeg.Metadata;
            check(Equals(tags.GetQuery("/app1/ifd/{ushort=274}"), orientation) &&
                Equals(tags.GetQuery("/app1/ifd/{ushort=271}"), "PrivateCameraModel"), $"camera fixture has EXIF orientation {orientation}");
            var data = (DataObject)Call("ClipboardData", path)!;
            var bitmap = (BitmapSource)data.GetData(DataFormats.Bitmap, false);
            var png = (MemoryStream)data.GetData("PNG", false);
            var decoded = new PngBitmapDecoder(png, BitmapCreateOptions.None, BitmapCacheOption.OnLoad).Frames.Single();
            int width = orientation is >= 5 and <= 8 ? 2 : 3;
            bool Matches(BitmapSource result)
            {
                if (result.PixelWidth != width || result.PixelHeight != 6 / width) return false;
                var pixels = new byte[24];
                new FormatConvertedBitmap(result, PixelFormats.Bgra32, null, 0).CopyPixels(pixels, width * 4, 0);
                return layout[orientation - 1].Select((c, i) => pixels[i * 4] / 40 == c - '0').All(ok => ok);
            }
            if (!Matches(bitmap) || !Matches(decoded)) failures.Add(orientation);
            check(png.ToArray().AsSpan().IndexOf("PrivateCameraModel"u8) < 0 && File.ReadAllBytes(path).SequenceEqual(original),
                $"camera {orientation} keeps the original file and strips its private tag from the PNG");
        }
        check(failures.Count == 0, "camera orientations in both clipboard formats, mismatches: " + string.Join(",", failures));
    }

    private static STGMEDIUM Render(System.Runtime.InteropServices.ComTypes.IDataObject data, string name, TYMED medium)
    {
        var format = new FORMATETC
        {
            cfFormat = unchecked((short)DataFormats.GetDataFormat(name).Id), dwAspect = DVASPECT.DVASPECT_CONTENT,
            lindex = -1, tymed = medium
        };
        data.GetData(ref format, out var storage);
        return storage;
    }

    private static bool NativeFormat(System.Runtime.InteropServices.ComTypes.IDataObject data, string name, TYMED medium)
    {
        var storage = Render(data, name, medium);
        try
        {
            if (storage.tymed != medium || storage.unionmember == 0) return false;
            if (medium == TYMED.TYMED_GDI) return GetObjectType(storage.unionmember) == 7;
            var pointer = GlobalLock(storage.unionmember);
            if (pointer == 0) return false;
            try { return Marshal.ReadInt64(pointer) == 0x0a1a0a0d474e5089; }
            finally { GlobalUnlock(storage.unionmember); }
        }
        finally { ReleaseStgMedium(ref storage); }
    }

    [DllImport("gdi32.dll")] private static extern uint GetObjectType(nint handle);
    [DllImport("kernel32.dll")] private static extern nuint GlobalSize(nint handle);
    [DllImport("kernel32.dll")] private static extern nint GlobalLock(nint handle);
    [DllImport("kernel32.dll")] private static extern bool GlobalUnlock(nint handle);
    [DllImport("ole32.dll")] private static extern void ReleaseStgMedium(ref STGMEDIUM storage);

    // Every desktop operation is supplied here, including all authorization and message callbacks.
    private sealed class FakeDesktop
    {
        public (nint Handle, int Pid) Window = (10, 17);
        public (string Identity, nint Handle) Editor = ("original", 25);
        public int WebFormat;
        public bool Idle = true, SeparatePath;
        public Action? OnDispatch;
        public int Confirms, Writes, EditorReads, SequenceReads;
        public bool Authorized = true, Busy, Persisted;
        public DataObject? Data;
        public uint Sequence = 81;
        public nint? Mode = 2, Supported = 1, Reply = 0;
        public Action? OnWindow, OnEditor, OnMode, OnConfirm, OnWrite, OnProbe, OnSequence;
        public readonly List<(nint Handle, uint Message, nint Format)> Messages = [];
        public bool NoPaste => Messages.All(x => x.Message is 0x45a or 0x432);

        public void Run(string file, bool copy = false, bool expired = false, CancellationToken token = default)
        {
            var job = new FileShortcutJob(copy ? "copy-image" : "paste", DateTimeOffset.UtcNow.AddMinutes(expired ? -1 : 1), "original", file, SeparatePath);
            Func<Task<bool>> confirm = () => { Confirms++; OnConfirm?.Invoke(); return Task.FromResult(Authorized); };
            var type = Agent.GetNestedType("PasteDesktop", BindingFlags.NonPublic)!;
            var fake = Activator.CreateInstance(type, (Func<(nint, int)>)(() => { OnWindow?.Invoke(); return Window; }),
                (Func<(string, nint, int)>)(() => { EditorReads++; OnEditor?.Invoke(); return (Editor.Identity, Editor.Handle, WebFormat); }),
                (Action<object, bool>)Publish, (Func<uint>)ClipboardSequence, (Func<int, uint>)PublishedSequence,
                (Func<nint, uint, nint, nint?>)Message, (Func<bool>)(() => Idle))!;
            ((Task)Call("RunPasteAsync", job, token, confirm, fake)!).GetAwaiter().GetResult();
        }

        private void Publish(object data, bool persist)
        {
            if (Confirms != 1 || !Authorized) throw new Exception("Missing authorization before publication");
            if (Busy) throw new ExternalException();
            Writes++;
            Data = (DataObject)data;
            Persisted = persist;
            OnWrite?.Invoke();
        }

        private uint ClipboardSequence()
        {
            SequenceReads++;
            return Sequence;
        }

        private uint PublishedSequence(int format)
        {
            if (Data is null) throw new Exception("Unexpected clipboard check before publication");
            var ready = format switch
            {
                2 => Data.GetDataPresent("PNG", false) && Data.GetDataPresent(DataFormats.Bitmap, false),
                13 => Data.GetDataPresent(DataFormats.UnicodeText, false),
                15 => Data.GetDataPresent(DataFormats.FileDrop, false),
                _ => throw new Exception("Unknown format")
            };
            var sequence = ClipboardSequence();
            OnSequence?.Invoke();
            return ready && sequence == Sequence ? sequence : 0;
        }

        private nint? Message(nint handle, uint message, nint format)
        {
            Messages.Add((handle, message, format));
            switch (message)
            {
                case 0x45a: OnMode?.Invoke(); return Mode;
                case 0x432: OnProbe?.Invoke(); return Supported;
                case 0x440: return Reply;
                case 0x102 or 0x319: OnDispatch?.Invoke(); return Reply;
                default: throw new Exception("Unexpected window message");
            }
        }
    }

    private static void WebDelivery(string root, Action<bool, string> check)
    {
        const string package = "OpenAI.Codex_2p2nqsd0c76g0";
        int Route(string name, string? family = null, string css = "") =>
            (int)Call("ApplicationFormat", name, family!, css)!;
        check(Route("chatgpt", package) == 13 && Route("codex", package) == 13 &&
            Route("chatgpt") == 0 && Route("codex", package + ".fake") == 0 && Route("other", package) == 0 &&
            Route("chatgpt", package, "xterm-helper-textarea") == 0, "path is restricted to packaged Codex, not ChatGPT or terminal");
        check(Route("msedge") == 15 && Route("chrome") == 15 && Route("electron") == 0,
            "browser and unknown executables cannot receive local paths as text");
        string Web(int format, int doc) => (string)Call("WebIdentity", "Chrome_WidgetWin_1", format, new[] { 42, doc })!;
        check(Web(13, 5) != Web(15, 5) && Web(15, 5) != Web(15, 6), "mode and document distinguish reused renderer elements");

        FakeDesktop Target(int format) => new() { Editor = ("original", 10), WebFormat = format, Reply = 1 };
        var image = Path.Combine(root, "现场 图 (2).PNG");
        File.Copy(Path.Combine(root, "样例.PNG"), image);
        var file = Path.Combine(root, "中文 报告 (3).pdf");
        File.WriteAllText(file, "fixture");
        foreach (string path in new[] { file, image })
        {
            var codex = Target(13);
            codex.Run(path);
            check(codex.Writes == 0 && codex.Confirms == 1 && !codex.Persisted && codex.Data is null &&
                codex.Messages.SequenceEqual(path.Select(c => ((nint)10, 0x102u, (nint)c))),
                $"Codex receives only the exact Unicode path, no clipboard write, Enter or global input: {Path.GetExtension(path)}");
            var browser = Target(15);
            browser.Run(path);
            check(browser.Writes == 1 && browser.Confirms == 1 && browser.Persisted &&
                browser.Data!.GetFormats(false).SequenceEqual([DataFormats.FileDrop]) &&
                ((string[])browser.Data.GetData(DataFormats.FileDrop, false)).Single() == path &&
                browser.Messages.SequenceEqual([(10, 0x319u, 38 << 16)]),
                $"web attachment uses one paste request with original file only: {Path.GetExtension(path)}");
        }
        var second = Target(13);
        second.SeparatePath = true;
        second.Busy = true;
        second.Run(file);
        check(second.Messages.SequenceEqual((" " + file).Select(c => ((nint)10, 0x102u, (nint)c))) &&
            second.Writes == 0 && second.Data is null, "separate a subsequent path without opening a busy clipboard");
        foreach (int format in new[] { 13, 15 })
        {
            var desk = Target(format);
            desk.Authorized = false;
            check(Rejected(() => desk.Run(file)) && desk.Writes == 0 && desk.NoPaste, "web delivery respects revoked grant");
            desk = Target(format);
            desk.OnConfirm = () => desk.Editor = ("new-document", 10);
            check(Rejected(() => desk.Run(image)) && desk.Writes == 0 && desk.NoPaste, "tab change before publication cancels");
            desk = Target(format);
            void BeforeDispatch(Action change)
            {
                if (format == 15) desk.OnWrite = change;
                else desk.OnEditor = () => { if (desk.SequenceReads == 1) change(); };
            }
            BeforeDispatch(() => desk.WebFormat = 28 - format);
            check(Rejected(() => desk.Run(image)) && desk.NoPaste, "changing route cannot redirect delivery");
            desk = Target(format);
            BeforeDispatch(() => desk.Idle = false);
            check(Rejected(() => desk.Run(file)) && desk.NoPaste, "mouse or modifier held before dispatch blocks delivery");
            desk = Target(format);
            if (format == 15) desk.OnSequence = () => desk.Sequence++;
            else BeforeDispatch(() => desk.Sequence++);
            check(Rejected(() => desk.Run(file)) && desk.NoPaste, "clipboard replaced before dispatch");
            desk = Target(format);
            if (format == 15) desk.OnSequence = () => desk.Editor = ("different-control", 10);
            else BeforeDispatch(() => desk.Editor = ("different-control", 10));
            check(Rejected(() => desk.Run(file)) && desk.NoPaste, "same window but new input blocks delivery");
            desk = Target(format);
            desk.Reply = null;
            check(Rejected(() => desk.Run(image)) && desk.Messages.Count == 1, "timeout never retries or switches payload");
            desk = Target(format);
            check(Rejected(() => desk.Run(file, expired: true)) && desk.Confirms == 0 && desk.Writes == 0, "stale web request cannot publish");
            foreach (var path in new[] { "relative", file + "\r\n", file + ":x", Path.Combine(root, "missing.png") })
                check(Rejected(() => desk.Run(path)) && desk.Confirms == 0 && desk.Writes == 0 && desk.NoPaste, "invalid path never reaches target");
        }
        var interrupted = Target(13);
        var noSequence = Target(13);
        noSequence.Sequence = 0;
        check(Rejected(() => noSequence.Run(file)) && noSequence.NoPaste && noSequence.Writes == 0,
            "unavailable sequence cannot authorize path insertion");
        interrupted.OnDispatch = () => interrupted.Editor = ("another", 10);
        check(Rejected(() => interrupted.Run(image)) && interrupted.Messages.Count == 1 && interrupted.Writes == 0,
            "stop on focus change during path insertion without replacing the clipboard");
        var copied = Target(13);
        copied.OnDispatch = () => copied.Sequence++;
        check(Rejected(() => copied.Run(file), contains: "剪贴板") && copied.Messages.Count == 1 && copied.Writes == 0,
            "stop on concurrent copy without restoring stale clipboard contents");
        var redirected = Target(13);
        redirected.OnDispatch = () => redirected.WebFormat = 15;
        check(Rejected(() => redirected.Run(file)) && redirected.Messages.Count == 1 && redirected.Writes == 0,
            "a route change mid-path cannot fall back to file paste");
        var refused = Target(15);
        refused.Reply = 0;
        check(Rejected(() => refused.Run(file)) && refused.Messages.Count == 1, "unhandled paste never falls back to a global shortcut");
    }

    private static void Delivery(string root, Action<bool, string> check)
    {
        string image = Path.Combine(root, "样例.PNG"), file = Path.Combine(root, "plain.txt");
        var desk = new FakeDesktop { Editor = ("original", 0) };
        check(Rejected(() => desk.Run(image), manual: true) && desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "an unrecognized virtual editor offers explicit copy without consuming the task or touching the clipboard");
        check(Rejected(() => desk.Run(file), unavailable: true) && desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "an unrecognized virtual editor cannot retry a file drop");
        desk = new FakeDesktop();
        desk.OnConfirm = () => desk.Editor = ("original", 0);
        check(Rejected(() => desk.Run(image), contains: "原编辑框") && desk.Confirms == 1 && desk.Writes == 0 && desk.NoPaste,
            "losing the dedicated editor during authorization never writes an image to a shared renderer");
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.Editor = ("original", 0);
        check(Rejected(() => desk.Run(image), contains: "原编辑框") && desk.Confirms == 1 && desk.Writes == 1 && desk.NoPaste,
            "losing the dedicated editor after publication cannot route paste to the foreground");
        var invalid = Path.Combine(root, "invalid-delivery.png");
        File.WriteAllBytes(invalid, File.ReadAllBytes(image)[..24]);
        foreach (var target in new[] { new FakeDesktop { Editor = ("original", 0) }, new FakeDesktop { Mode = 1 } })
            check(Rejected(() => target.Run(invalid), contains: "安全解码", unavailable: true) &&
                target.Confirms == 0 && target.Writes == 0 && target.Messages.Count == 0,
                "truncated PNG disables paste retry without offering copy or messaging a virtual or text-only editor");
        using (var oversized = File.Create(invalid)) oversized.SetLength(16 * 1024 * 1024 + 1);
        desk = new FakeDesktop { Editor = ("original", 0) };
        check(Rejected(() => desk.Run(invalid), contains: "安全解码", unavailable: true) &&
            desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "oversized image disables paste retry without consuming the virtual editor grant");
        desk = new FakeDesktop { Editor = ("other", 0) };
        check(Rejected(() => desk.Run(invalid), contains: "原编辑框") && desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "a different editor rejects before decoding and cannot offer an unchecked image");
        desk = new FakeDesktop { OnEditor = () => throw new UnauthorizedAccessException() };
        try { desk.Run(invalid); throw new Exception("Expected editor denial before image decoding"); }
        catch (UnauthorizedAccessException) { check(desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "denied editor access precedes image decoding"); }
        desk = new FakeDesktop();
        desk.Run(image, copy: true);
        check(desk.Confirms == 1 && desk.Writes == 1 && desk.Persisted && desk.EditorReads == 0 && desk.Messages.Count == 0 &&
            NativeFormat(desk.Data!, "PNG", TYMED.TYMED_HGLOBAL) && NativeFormat(desk.Data!, DataFormats.Bitmap, TYMED.TYMED_GDI),
            "explicit manual copy persists PNG and Bitmap and sends no window messages");
        desk = new FakeDesktop();
        desk.OnWrite = () => desk.Data = new DataObject(DataFormats.Bitmap, desk.Data!.GetImage());
        check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Writes == 1 && desk.Messages.Count == 0,
            "manual copy cannot report success when PNG was not retained");
        desk = new FakeDesktop { Sequence = 0 };
        check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Writes == 1 && desk.Messages.Count == 0,
            "manual copy cannot report success when clipboard ownership is lost");
        foreach (var window in new (nint, int)[] { (11, 17), (10, 18) })
        {
            desk = new FakeDesktop();
            desk.OnWrite = () => desk.Window = window;
            check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Confirms == 1 && desk.Writes == 1 &&
                desk.EditorReads == 0 && desk.Messages.Count == 0, "window or owner changed during manual copy: warn without retrying or pasting");
        }
        desk = new FakeDesktop();
        desk.OnWrite = () => desk.OnWindow = () => throw new UnauthorizedAccessException();
        check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Writes == 1 && desk.Messages.Count == 0,
            "inaccessible desktop after publication warns that the image may already have been copied");
        desk = new FakeDesktop();
        desk.OnWrite = () => desk.OnWindow = () => desk.Sequence++;
        check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Writes == 1 && desk.Messages.Count == 0,
            "replacement during the final window check cannot report a successful copy");
        desk = new FakeDesktop();
        check(Rejected(() => desk.Run(file, copy: true)) && desk.Confirms == 0 && desk.Writes == 0, "manual image action rejects ordinary files");
        desk = new FakeDesktop { Authorized = false };
        check(Rejected(() => desk.Run(image, copy: true), contains: "授权") && desk.Confirms == 1 &&
            desk.Writes == 0 && desk.Messages.Count == 0, "declined explicit copy never publishes or dispatches");
        desk = new FakeDesktop { Mode = 2 | 8 | 32 };
        desk.Run(image);
        check(desk.Persisted && desk.Writes == 1 && desk.Messages.SequenceEqual([(25, 0x45au, 0), (25, 0x432u, 2), (25, 0x440u, 2)]),
            "verified rich editor receives only a mode query, CF_BITMAP probe and one targeted CF_BITMAP paste");
        desk = new FakeDesktop();
        desk.Run(file);
        check(desk.Persisted && desk.Messages.SequenceEqual([(25, 0x45au, 0), (25, 0x432u, 15), (25, 0x440u, 15)]),
            "file drop uses its own explicit format and never requests text");
        foreach (var mode in new nint?[] { 0, 1, 3, null })
        {
            desk = new FakeDesktop { Mode = mode };
            check(Rejected(() => desk.Run(image), manual: true) && desk.Confirms == 0 && desk.Writes == 0 && desk.NoPaste,
                "unknown, text-only, contradictory or timed-out rich text mode leaves manual copy available");
            desk = new FakeDesktop { Mode = mode };
            check(Rejected(() => desk.Run(file), unavailable: true) && desk.Confirms == 0 && desk.Writes == 0 &&
                desk.Messages.SequenceEqual([(25, 0x45au, 0)]), "unsupported rich text mode disables file retry before confirmation");
        }
        desk = new FakeDesktop { Mode = 1 };
        desk.OnMode = () => desk.Editor = ("other", 0);
        check(Rejected(() => desk.Run(file)) && desk.Confirms == 0 && desk.Writes == 0 && desk.NoPaste,
            "focus loss takes precedence over an unsupported mode and leaves file retry available");
        desk = new FakeDesktop();
        desk.OnMode = () => desk.Editor = ("other", 25);
        check(Rejected(() => desk.Run(image), manual: true) && desk.Confirms == 0 && desk.Writes == 0 && desk.NoPaste,
            "UIA change before confirmation preserves manual copy");
        desk = new FakeDesktop { Authorized = false };
        check(Rejected(() => desk.Run(image)) && desk.Writes == 0 && desk.NoPaste, "authorization refused before publication");
        desk = new FakeDesktop();
        desk.OnConfirm = () => desk.Editor = ("other", 25);
        check(Rejected(() => desk.Run(image)) && desk.Writes == 0 && desk.NoPaste, "focus changes during confirmation prevent publication");
        desk = new FakeDesktop();
        desk.OnConfirm = () => desk.Window = (10, 18);
        check(Rejected(() => desk.Run(image, copy: true)) && desk.Writes == 0 && desk.Messages.Count == 0,
            "manual copy also stops on window owner change during confirmation");
        desk = new FakeDesktop { Busy = true };
        check(Rejected(() => desk.Run(image)) && desk.NoPaste && desk.Writes == 0, "busy clipboard stops automatic paste");
        desk = new FakeDesktop { OnWrite = () => throw new ExternalException() };
        check(Rejected(() => desk.Run(image, copy: true), contains: "图片可能已复制") &&
            desk.Confirms == 1 && desk.Writes == 1 && desk.Persisted && desk.Data != null &&
            desk.SequenceReads == 0 && desk.EditorReads == 0 && desk.Messages.Count == 0,
            "manual copy with a late publish error warns the image may already be copied without retrying");
        foreach (var path in new[] { image, file })
        {
            desk = new FakeDesktop { OnWrite = () => throw new ExternalException() };
            check(Rejected(() => desk.Run(path), contains: "可能已复制。未请求粘贴") &&
                desk.Confirms == 1 && desk.Writes == 1 && desk.Persisted && desk.Data != null &&
                desk.SequenceReads == 0 && desk.Messages.SequenceEqual([(25, 0x45au, 0)]),
                $"late publish error warns of possible copy and no paste request: {Path.GetExtension(path)}");
        }
        desk = new FakeDesktop();
        desk.OnConfirm = () => desk.Editor = ("other", 26);
        check(Rejected(() => desk.Run(file), contains: "原编辑框") && desk.Confirms == 1 && desk.Writes == 0 &&
            desk.Messages.SequenceEqual([(25, 0x45au, 0)]), "changing both editor and handle at confirmation stops file publication");
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.Editor = ("other", 26);
        check(Rejected(() => desk.Run(image), contains: "原编辑框") && desk.Confirms == 1 && desk.Writes == 1 &&
            desk.Messages.SequenceEqual([(25, 0x45au, 0), (25, 0x432u, 2)]), "switching editors after publication stops the requested image paste");
        desk = new FakeDesktop { OnWindow = () => throw new Exception("Expired copy must not query the desktop") };
        check(Rejected(() => desk.Run(image, copy: true, expired: true)) && desk.Confirms == 0 && desk.Writes == 0 &&
            desk.EditorReads == 0 && desk.Messages.Count == 0, "expired manual copy stops before window access or confirmation");
        desk = new FakeDesktop();
        desk.OnWrite = () => desk.Editor = ("original", 26);
        check(Rejected(() => desk.Run(image)) && desk.Messages.Count == 1 && desk.NoPaste, "new focused handle after publication never receives a probe");
        desk = new FakeDesktop { Sequence = 0 };
        check(Rejected(() => desk.Run(image)) && desk.Messages.Count == 1 && desk.NoPaste, "lost ownership after publication stops dispatch");
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.Sequence++;
        check(Rejected(() => desk.Run(image)) && desk.NoPaste, "clipboard replacement during format query stops dispatch");
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.Editor = ("other", 25);
        check(Rejected(() => desk.Run(image)) && desk.NoPaste, "focus changes during format query stop dispatch");
        foreach (var changed in new (string, nint)[] { ("other", 25), ("original", 0), ("original", 26) })
        {
            desk = new FakeDesktop();
            desk.OnProbe = () => desk.OnSequence = () => desk.Editor = changed;
            check(Rejected(() => desk.Run(image), contains: "原编辑框") && desk.Confirms == 1 && desk.Writes == 1 &&
                desk.Messages.SequenceEqual([(25, 0x45au, 0), (25, 0x432u, 2)]),
                $"focus change during final clipboard verification blocks image delivery: {changed}");
        }
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.OnSequence = () => desk.Editor = ("other", 25);
        check(Rejected(() => desk.Run(file), contains: "原编辑框") && desk.Writes == 1 &&
            desk.Messages.SequenceEqual([(25, 0x45au, 0), (25, 0x432u, 15)]),
            "same handle with a new editor during clipboard verification blocks file delivery");
        desk = new FakeDesktop();
        desk.OnProbe = () => desk.OnEditor = () => desk.Sequence++;
        check(Rejected(() => desk.Run(image), contains: "剪贴板") && desk.Writes == 1 && desk.NoPaste,
            "a clipboard replacement during the last editor check blocks delivery");
        desk = new FakeDesktop();
        desk.OnSequence = () => { if (desk.SequenceReads == 2) desk.Window = (10, 18); };
        check(Rejected(() => desk.Run(image, copy: true), contains: "可能已复制") && desk.Writes == 1 &&
            desk.EditorReads == 0 && desk.Messages.Count == 0, "owner change during clipboard verification cannot confirm manual copy");
        foreach (var supported in new nint?[] { 0, null })
        {
            desk = new FakeDesktop { Supported = supported };
            check(Rejected(() => desk.Run(image)) && desk.Persisted && desk.NoPaste, "unsupported or timed-out format leaves persistent image for manual paste");
            desk = new FakeDesktop { Supported = supported };
            check(Rejected(() => desk.Run(file), unavailable: true) && desk.Confirms == 1 && desk.Writes == 1 && desk.NoPaste,
                "unsupported file drop after confirmation never offers another paste");
        }
        desk = new FakeDesktop { Reply = null };
        check(Rejected(() => desk.Run(image)) && desk.Messages.Count(x => x.Message == 0x440) == 1, "timed-out paste never retries");
        desk = new FakeDesktop();
        check(Rejected(() => desk.Run(image, expired: true)) && desk.Confirms == 0 && desk.Writes == 0 && desk.Messages.Count == 0,
            "expired job cannot probe an editor or write the clipboard");
        using var cancel = new CancellationTokenSource();
        desk.OnProbe = cancel.Cancel;
        try { desk.Run(image, token: cancel.Token); throw new Exception("Cancellation ignored"); }
        catch (OperationCanceledException) { check(desk.NoPaste, "cancellation during probe prevents final dispatch"); }
        desk = new FakeDesktop();
        using var lastCheck = new CancellationTokenSource();
        desk.OnProbe = () => desk.OnSequence = lastCheck.Cancel;
        try { desk.Run(image, token: lastCheck.Token); throw new Exception("Late cancellation ignored"); }
        catch (OperationCanceledException) { check(desk.Writes == 1 && desk.NoPaste,
            "cancellation while verifying the clipboard after the probe prevents delivery"); }
    }

    private sealed class PathFixture(FileShortcutJob job)
    {
        private readonly string id = Guid.NewGuid().ToString("N");
        private nint item;
        public DateTimeOffset Now = DateTimeOffset.UtcNow;
        public (nint Handle, int Pid) Window = (10, 17);
        public bool Authorized = true, Busy, ParseFailed;
        public int ShellResult, Windows, Confirms, Parses, Selections, Writes, Checks;
        public uint Sequence = 81;
        public Action? OnWindow, OnConfirm, OnParse, OnAction;
        public DataObject? Data;
        public FileShortcutReport? Report;
        public bool Untouched => Parses == 0 && Selections == 0 && Writes == 0 && Checks == 0;

        public string? Run(CancellationToken token = default)
        {
            var type = Agent.GetNestedType("PathDesktop", BindingFlags.NonPublic)
                ?? throw new Exception("Missing isolated desktop for reveal and copy-path");
            var desktop = Activator.CreateInstance(type, (Func<(nint, int)>)ReadWindow, (Func<DateTimeOffset>)(() => Now),
                (Func<string, nint>)Parse, (Func<nint, uint, nint, uint, int>)Select,
                (Action<object, bool>)Publish, (Func<int, uint>)PublishedSequence)!;
            var task = (Task<int>)Call("ExecuteCoreAsync", new RuntimeClient(Send), id, token, desktop)!;
            if (task.GetAwaiter().GetResult() != 0 || Report is not { Paths: null, Target: null, CanCopyImage: false, PasteUnavailable: false })
                throw new Exception("Expected a path action result without returned data or paste fallback");
            return Report.Error;
        }

        private Task<RuntimeResponse> Send(RuntimeRequest request, CancellationToken token)
        {
            if (request.RequestId != id || Report != null) throw new Exception("Unexpected shortcut request");
            switch (request.Command)
            {
                case "file-shortcut-claim":
                    return Task.FromResult(new RuntimeResponse(true, "", PayloadJson: JsonSerializer.Serialize(job, RuntimeProtocol.JsonOptions)));
                case "file-shortcut-confirm" when Confirms == 0 && Windows > 0 && Untouched:
                    Confirms++;
                    OnConfirm?.Invoke();
                    return Task.FromResult(new RuntimeResponse(Authorized, ""));
                case "file-shortcut-complete":
                    Report = request.ShortcutReport;
                    return Task.FromResult(new RuntimeResponse(true, ""));
                default: throw new Exception("Unexpected shortcut command or confirmation order");
            }
        }

        private (nint, int) ReadWindow() { Windows++; OnWindow?.Invoke(); return Window; }

        private nint Parse(string path)
        {
            if (Confirms != 1 || !Authorized || path != job.PublishedPath || job.Action != "reveal")
                throw new Exception("Unexpected Shell parse");
            Parses++;
            OnParse?.Invoke();
            return item = ParseFailed ? 0 : Marshal.AllocCoTaskMem(2);
        }

        private int Select(nint pidl, uint count, nint children, uint flags)
        {
            if (pidl == 0 || pidl != item || count != 0 || children != 0 || flags != 0)
                throw new Exception("Expected only the absolute file PIDL for single-item selection");
            Selections++;
            OnAction?.Invoke();
            return ShellResult;
        }

        private void Publish(object data, bool persist)
        {
            if (Confirms != 1 || !Authorized || job.Action != "copy-path" || !persist)
                throw new Exception("Unexpected path publication");
            Writes++;
            if (Busy) throw new ExternalException();
            Data = (DataObject)data;
            OnAction?.Invoke();
        }

        private uint PublishedSequence(int format)
        {
            if (Data == null || format != 13) throw new Exception("Expected CF_UNICODETEXT after path publication");
            Checks++;
            return Sequence;
        }
    }

    private static void PathActions(string root, Action<bool, string> check)
    {
        var path = Path.Combine(root, "中文 & 100%, (1).png");
        File.WriteAllText(path, "No image decoding");
        var reveal = new FileShortcutJob("reveal", DateTimeOffset.UtcNow.AddMinutes(1), PublishedPath: path);
        var copy = reveal with { Action = "copy-path" };
        var desk = new PathFixture(reveal);
        check(desk.Run() == null && desk.Parses == 1 && desk.Selections == 1 && desk.Writes == 0 && desk.Checks == 0,
            "reveal selects only the published item once and never accesses the clipboard");
        desk = new PathFixture(copy);
        check(desk.Run() == null && desk.Writes == 1 && desk.Checks > 0 && desk.Parses == 0 && desk.Selections == 0 &&
            desk.Data!.GetFormats(false).SequenceEqual([DataFormats.UnicodeText]) && (string)desk.Data.GetData(DataFormats.UnicodeText, false) == path,
            "copy-path persists only the exact Unicode path without invoking the Shell or decoding the file");
        foreach (var job in new[] { reveal, copy })
        {
            foreach (var invalid in new[] { job with { Target = "" }, job with { Target = "editor" }, job with { PublishedPath = null },
                job with { PublishedPath = "relative.png" }, job with { PublishedPath = @"\\server\share\file" },
                job with { PublishedPath = root }, job with { PublishedPath = path + ":stream" },
                job with { PublishedPath = path + ".missing" }, job with { PublishedPath = Path.Combine(root, ".", Path.GetFileName(path)) } })
            {
                desk = new PathFixture(invalid);
                check(desk.Run() is { Length: > 0 } && desk.Confirms == 0 && desk.Untouched, job.Action + " rejects invalid target or path");
            }
            desk = new PathFixture(job) { OnWindow = () => throw new UnauthorizedAccessException() };
            check(desk.Run()?.Contains("普通桌面") == true && desk.Confirms == 0 && desk.Untouched,
                job.Action + " requires an ordinary desktop before requesting confirmation");
            desk = new PathFixture(job) { Authorized = false };
            check(desk.Run()?.Contains("授权") == true && desk.Confirms == 1 && desk.Untouched, job.Action + " obeys denied confirmation");
            desk = new PathFixture(job) { Now = job.ExpiresAt };
            check(desk.Run()?.Contains("过期") == true && desk.Windows == 0 && desk.Confirms == 0 && desk.Untouched, job.Action + " rejects expiry before desktop access");
            desk = new PathFixture(job);
            desk.OnWindow = () => desk.Now = job.ExpiresAt;
            check(desk.Run()?.Contains("过期") == true && desk.Confirms == 0 && desk.Untouched, job.Action + " rechecks expiry before confirmation");
            foreach (bool after in new[] { false, true })
            {
                void During(Action change) { if (after) desk.OnAction = change; else desk.OnConfirm = change; }
                bool ExpectedCalls() => after ? desk.Selections + desk.Writes == 1 : desk.Untouched;
                var phase = job.Action + (after ? " after action" : " during confirmation");
                desk = new PathFixture(job);
                During(() => desk.Window = after ? (11, 17) : (10, 18));
                if (after && job.Action == "reveal")
                    check(desk.Run() == null && ExpectedCalls(), "opening the requested Explorer window can move it to the foreground");
                else
                    check(desk.Run()?.Contains("前台") == true && ExpectedCalls(), "changed foreground " + phase);
                desk = new PathFixture(job);
                During(() => desk.Now = job.ExpiresAt);
                check(desk.Run()?.Contains("过期") == true && ExpectedCalls(), "expired " + phase);
                desk = new PathFixture(job);
                using var cancel = new CancellationTokenSource();
                During(cancel.Cancel);
                try { desk.Run(cancel.Token); throw new Exception("Cancellation ignored"); }
                catch (OperationCanceledException) { check(desk.Report == null && ExpectedCalls(), "cancelled " + phase); }
            }
        }
        desk = new PathFixture(reveal);
        desk.OnParse = () => desk.Window = (11, 17);
        check(desk.Run()?.Contains("前台") == true && desk.Selections == 0, "foreground change during Shell parsing stops selection");
        desk = new PathFixture(reveal);
        desk.OnParse = () => desk.Now = reveal.ExpiresAt;
        check(desk.Run()?.Contains("过期") == true && desk.Selections == 0, "expiry during Shell parsing stops selection");
        using var cancelParse = new CancellationTokenSource();
        desk = new PathFixture(reveal) { OnParse = cancelParse.Cancel };
        try { desk.Run(cancelParse.Token); throw new Exception("Cancellation ignored"); }
        catch (OperationCanceledException) { check(desk.Selections == 0 && desk.Report == null, "cancellation during Shell parsing stops selection"); }
        desk = new PathFixture(reveal) { ParseFailed = true };
        check(desk.Run()?.Contains("定位") == true && desk.Selections == 0, "failed Shell parse never selects an item");
        desk = new PathFixture(reveal) { ShellResult = unchecked((int)0x80004005) };
        check(desk.Run()?.Contains("定位") == true && desk.Selections == 1, "failed selection reports an error without retry");
        desk = new PathFixture(copy) { Busy = true };
        check(desk.Run()?.Contains("剪贴板") == true && desk.Writes == 1 && desk.Checks == 0, "busy clipboard never retries or pastes");
        desk = new PathFixture(copy) { Sequence = 0 };
        check(desk.Run()?.Contains("剪贴板") == true && desk.Writes == 1, "lost clipboard ownership cannot report successful copy");
    }

    private static void Editors(Action<bool, string> check)
    {
        var properties = new Dictionary<AutomationProperty, object>
        {
            [AutomationElement.ProcessIdProperty] = 17,
            [AutomationElement.HasKeyboardFocusProperty] = true,
            [AutomationElement.IsEnabledProperty] = true,
            [AutomationElement.IsOffscreenProperty] = false,
            [AutomationElement.IsPasswordProperty] = false,
            [AutomationElement.ControlTypeProperty] = ControlType.Edit,
            [ValuePattern.IsReadOnlyProperty] = false
        };
        void Verify(object? textReadOnly = null, bool nativeVisible = false) => Call("CheckEditor", 17,
            (Func<AutomationProperty, object>)(key => properties[key]), (Func<object>)(() => textReadOnly ?? AutomationElement.NotSupported),
            (Func<bool>)(() => nativeVisible));
        Verify();
        foreach (var (key, value) in properties.ToArray())
        {
            properties[key] = value is bool flag ? !flag : key == AutomationElement.ProcessIdProperty ? 18 : ControlType.Button;
            check(Rejected(() => Verify(false)), "editor refuses unsafe " + key.ProgrammaticName);
            properties[key] = AutomationElement.NotSupported;
            check(Rejected(() => Verify()), "editor refuses unknown " + key.ProgrammaticName);
            properties[key] = value;
        }
        properties[AutomationElement.ControlTypeProperty] = ControlType.Document;
        properties[AutomationElement.IsOffscreenProperty] = AutomationElement.NotSupported;
        Verify(nativeVisible: true);
        check(Rejected(() => Verify()), "missing offscreen metadata requires native visibility evidence");
        properties[AutomationElement.IsPasswordProperty] = AutomationElement.NotSupported;
        check(Rejected(() => Verify(nativeVisible: true)), "visible native editor cannot override unknown password state");
        properties[AutomationElement.IsPasswordProperty] = false;
        properties[AutomationElement.IsOffscreenProperty] = true;
        check(Rejected(() => Verify(nativeVisible: true)), "native visibility never overrides an explicitly offscreen editor");
        properties[AutomationElement.IsOffscreenProperty] = false;
        properties[ValuePattern.IsReadOnlyProperty] = AutomationElement.NotSupported;
        Verify(false);
        check(Rejected(() => Verify(true)), "document requires explicit writable metadata and no text access");
        bool Direct(nint hwnd, string name, int style = 1) => (bool)Call("DedicatedEditor", hwnd, (nint)25, (nint)10, name, style)!;
        check(Direct(25, "RichEdit20W") && Direct(25, "RICHEDIT50W"), "only a dedicated native RichEdit supports format-specific dispatch");
        check(!Direct(25, "Edit") && !Direct(25, "WindowsForms10.EDIT.app") && !Direct(25, "RichEdit") && !Direct(0, "RichEdit50W"),
            "plain text, old RichEdit and virtual controls cannot receive a picture message");
        check(!Direct(0, "Chrome_RenderWidgetHostHWND") && !Direct(25, "Chrome_RenderWidgetHostHWND") && !Direct(0, "Edit") &&
            !Direct(25, "RichEditContainer"), "Chromium widgets do not qualify for native RichEdit messages");
        check(Rejected(() => Direct(25, "Edit", 0x20)) && Rejected(() => Direct(25, "RichEdit20W", 0x800)) &&
            Rejected(() => Direct(25, "Edit", 0)), "password, read-only and unknown native styles fail closed");
        void Require(string target, nint handle, bool image) =>
            Call("RequireTarget", ("original", handle), target, image);
        Require("original", 25, true);
        check(Rejected(() => Require("changed", 25, true), manual: true) && Rejected(() => Require("changed", 25, false)),
            "focus changes stop direct paste and offer manual copy only for images");
        check(Rejected(() => Require("original", 0, true), manual: true) && Rejected(() => Require("original", 0, false), unavailable: true),
            "unsupported virtual editors offer image copy but disable ordinary file retry");
        string Identify(int pid = 17, long start = 101, uint thread = 77, nint window = 10, nint focus = 25, nint hwnd = 0,
            string name = "Chrome_RenderWidgetHostHWND", int element = 11) =>
            (string)Call("EditorIdentity", pid, start, thread, window, focus, hwnd, name, new[] { 42, element })!;
        var id = Identify();
        check(id.Length == 64 && id == Identify() && id != Identify(element: 12),
            "different UIA editors in one Electron container have distinct opaque identities");
        check(new[] { Identify(pid: 18), Identify(start: 102), Identify(thread: 78), Identify(window: 11), Identify(focus: 26),
            Identify(hwnd: 25), Identify(name: "RichEdit50W") }.All(changed => changed != id),
            "identity binds process lifetime, GUI thread, window, focus, native handle and class");
    }
}
