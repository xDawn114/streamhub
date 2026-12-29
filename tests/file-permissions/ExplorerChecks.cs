using System.Reflection;
using StreamHub.Host.Runtime;

public static class ExplorerChecks
{
    public sealed record Item(string Path, bool IsFileSystem = true, bool IsFolder = false, bool IsLink = false);
    public sealed class Collection(params object[] items)
    {
        public bool ChangeAfterRead { get; init; }
        private bool read;
        public int Count => items.Length + (read && ChangeAfterRead ? 1 : 0);
        public object Item(int index) { read = true; return items[index]; }
    }
    public sealed record Browser(long HWND, Collection Items)
    {
        public Browser Document => this;
        public Collection SelectedItems() => Items;
    }

    public static void Run(Action<bool, string> check)
    {
        var agent = typeof(FileTransferVault).Assembly.GetType("StreamHub.Host.Runtime.FileShortcutAgent")!;
        var method = agent.GetMethod("SelectedItems", BindingFlags.Static | BindingFlags.NonPublic)!;
        Func<object, nint> noTab = _ => throw new Exception("Unexpected tab query");
        string[] Read(params Browser[] windows) => (string[])method.Invoke(null, [new Collection(windows), (nint)101, (nint)0, noTab])!;
        void RejectCall(string label, Action call)
        {
            try { call(); throw new Exception(label); }
            catch (TargetInvocationException ex) when (ex.InnerException?.GetType().Name == "Rejected") { check(true, label); }
        }
        void Reject(string label, params Browser[] windows) => RejectCall(label, () => Read(windows));
        var front = new Browser(101, new Collection(new Item("first"), new Item("second")));
        var back = new Browser(102, new Collection(new Item("other")));
        check(Read(back, front).SequenceEqual(["first", "second"]), "Explorer reads only explicit foreground multi-selection");
        Reject("background Explorer window cannot substitute for foreground", back);
        Reject("multiple views matching the foreground HWND are ambiguous", front, front);
        Reject("empty selection has no inferred file", new Browser(101, new Collection()));
        foreach (var item in new[] { new Item("virtual", false), new Item("folder", IsFolder: true), new Item("link", IsLink: true) })
            Reject("mixed selection rejects " + item.Path, new Browser(101, new Collection(new Item("valid"), item)));
        Reject("duplicate paths are not distinct selections", new Browser(101, new Collection(new Item("a"), new Item("A"))));
        Reject("an unnamed item rejects the entire set", new Browser(101, new Collection(new Item("a"), new Item(""))));
        Reject("selection count changes during COM enumeration", new Browser(101, new Collection(new Item("a")) { ChangeAfterRead = true }));
        RejectCall("window collection changes during COM enumeration", () => method.Invoke(null,
            [new Collection(front) { ChangeAfterRead = true }, (nint)101, (nint)0, noTab]));
        var files = Enumerable.Range(1, 65).Select(i => new Item($@"D:\shared\照片 {i}.png")).ToArray();
        check(Read(new Browser(101, new Collection(files[..64]))).SequenceEqual(files.Take(64).Select(x => x.Path)),
            "64 explicit selections retain their names and order");
        Reject("65 selections rejected without truncating", new Browser(101, new Collection(files)));

        var another = new Browser(101, new Collection(new Item("background")));
        string[] ReadTab(Func<object, nint> resolve, params Browser[] windows) =>
            (string[])method.Invoke(null, [new Collection(windows), (nint)101, (nint)77, resolve])!;
        nint Resolve(object view) => ReferenceEquals(view, front) ? 77 : 78;
        check(ReadTab(Resolve, another, front).SequenceEqual(["first", "second"]), "focused Explorer tab wins over earlier background selection");
        check(ReadTab(Resolve, front, another, back).SequenceEqual(["first", "second"]), "focused tab wins regardless of enumeration order");
        RejectCall("no matching tab cannot substitute another view", () => ReadTab(Resolve, another));
        RejectCall("two views reporting the same active tab are ambiguous", () => ReadTab(_ => 77, front, another));
        int tabReads = 0;
        RejectCall("Shell view identity changes while reading files", () => ReadTab(_ => ++tabReads == 1 ? 77 : 78, front));
        var stable = agent.GetMethod("StableSelection", BindingFlags.Static | BindingFlags.NonPublic)!;
        (nint, int) window = (101, 12);
        string[] ReadTwice(string[] second, Func<(nint, int)>? foreground = null, Func<nint>? tab = null)
        {
            int reads = 0;
            Func<nint, string[]> snapshot = _ => ++reads == 1 ? Read(back, front) : second;
            foreground ??= () => window;
            tab ??= () => 77;
            return (string[])stable.Invoke(null, [window, foreground, tab, snapshot])!;
        }
        string[] same = ["first", "second"];
        check(ReadTwice(["second", "first"]).SequenceEqual(same), "stable set can be enumerated in a different order");
        check(ReadTwice(same, tab: () => 0).SequenceEqual(same), "single view without a tab host supports multi-select");
        RejectCall("selection changes with same count", () => ReadTwice(["first", "third"]));
        RejectCall("second snapshot lost one item", () => ReadTwice(["first"]));
        RejectCall("second snapshot added one item", () => ReadTwice(["first", "second", "third"]));
        int tabs = 0;
        RejectCall("tab changed despite identical paths", () => ReadTwice(same, tab: () => ++tabs));
        int windowsRead = 0;
        RejectCall("window changes between snapshots", () => ReadTwice(same, () => ++windowsRead == 2 ? (102, 12) : window));
        windowsRead = 0;
        RejectCall("same HWND belongs to another process after enumeration", () => ReadTwice(same, () => ++windowsRead == 3 ? (101, 13) : window));
    }
}
