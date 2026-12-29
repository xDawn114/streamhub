using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Windows.Automation;
using Clipboard = System.Windows.Clipboard;

namespace StreamHub.Host.Runtime;

internal static partial class FileShortcutAgent
{
    private const string Refocus = "原编辑框已变化或不可用，请点回原编辑框后重新选择文件，或从接收目录手动添加附件。";
    private const string UnsafeEditor = "请关闭安全提示，选择非密码、可编辑的输入框。若应用无法验证，请普通上传后从电脑接收目录手动添加附件。";
    private const string NoTarget = "此编辑框无法定向粘贴，请用应用的添加附件功能选择电脑接收目录中的文件。";
    private const string ClipboardChanged = "无法确认电脑剪贴板仍是本次内容，已停止粘贴。请从接收目录手动添加文件。";
    private const string CopyUnconfirmed = "未能确认复制结果，图片可能已复制到电脑剪贴板。请核对剪贴板内容和目标窗口后再手动粘贴。";
    private const uint EmGetTextMode = 0x400 + 90, EmCanPaste = 0x400 + 50, EmPasteSpecial = 0x400 + 64;
    private const int CfBitmap = 2, CfUnicodeText = 13, CfFileDrop = 15;
    private const uint WmChar = 0x102, WmAppCommand = 0x319;
    private const int AppCommandPaste = 38 << 16;

    private sealed record PathDesktop(Func<(nint Handle, int Pid)> Window, Func<DateTimeOffset> Now,
        Func<string, nint> Parse, Func<nint, uint, nint, uint, int> Select,
        Action<object, bool> Publish, Func<int, uint> PublishedSequence);

    private static async Task<bool> ConfirmAsync(RuntimeClient runtime, string id, CancellationToken token) =>
        (await runtime.SendAsync(new("file-shortcut-confirm", RequestId: id), token)).Success;

    private static async Task RunPathAsync(RuntimeClient runtime, string id, FileShortcutJob job, CancellationToken token, PathDesktop desktop)
    {
        CheckDeadline();
        if (job.Target is not null) throw new Rejected("定位文件和复制路径不接受编辑框目标，请重新选择已上传的文件。");
        var path = LocalUpload(job.PublishedPath);

        var window = ReadWindow();
        CheckDeadline();
        if (!await ConfirmAsync(runtime, id, token))
            throw new Rejected("文件操作授权已失效，请重新连接远控并选择文件。");
        Recheck();
        if (job.Action == "reveal")
        {
            RevealFile(path, desktop, Recheck);
            // A successful Shell request may already have moved Explorer to the foreground.
            CheckDeadline();
            return;
        }
        try { desktop.Publish(UploadData(path, CfUnicodeText), true); }
        catch (ExternalException) { throw new Rejected("电脑剪贴板正忙，请关闭占用剪贴板的应用后重试。"); }
        if (desktop.PublishedSequence(CfUnicodeText) == 0)
            throw new Rejected("无法确认文件路径已复制到电脑剪贴板，请重新复制路径。");
        Recheck();

        (nint Handle, int Pid) ReadWindow()
        {
            try { return desktop.Window(); }
            catch (Exception error) when (error is Rejected or ExternalException or UnauthorizedAccessException or
                InvalidOperationException or ArgumentException) { throw new Rejected(Unlock); }
        }

        void CheckDeadline()
        {
            token.ThrowIfCancellationRequested();
            if (job.ExpiresAt <= desktop.Now()) throw new Rejected("文件操作已过期，请检查电脑上的操作结果后重试。");
        }

        void Recheck()
        {
            CheckDeadline();
            if (ReadWindow() != window) throw new Rejected("电脑前台窗口已变化，请检查操作结果并切回原窗口后重试。");
            CheckDeadline();
        }
    }

    private static string LocalUpload(string? path)
    {
        if (string.IsNullOrEmpty(path) || !Path.IsPathFullyQualified(path) || !char.IsAsciiLetter(path[0]) ||
            path[1] != ':' || path.AsSpan(2).Contains(':') || path.Any(char.IsControl) || Path.GetFullPath(path) != path ||
            new DriveInfo(path).DriveType is not (DriveType.Fixed or DriveType.Removable or DriveType.Ram))
            throw new Rejected("仅支持本次已上传到电脑本地接收目录的文件，请重新选择文件。");
        var file = new FileInfo(path);
        if (!file.Exists || (file.Attributes & FileAttributes.ReparsePoint) != 0)
            throw new Rejected("接收文件不存在或已变更，请重新上传文件。");

        return path;
    }

    private sealed record PasteDesktop(Func<(nint Handle, int Pid)> Window, Func<(string Identity, nint Handle, int WebFormat)> Editor,
        Action<object, bool> Publish, Func<uint> ClipboardSequence, Func<int, uint> PublishedSequence,
        Func<nint, uint, nint, nint?> Message, Func<bool> InputIdle);

    private static Task PasteAsync(RuntimeClient runtime, string id, FileShortcutJob job, CancellationToken token) =>
        RunPasteAsync(job, token, () => ConfirmAsync(runtime, id, token), new(OrdinaryWindow, CurrentEditor,
            Clipboard.SetDataObject, GetClipboardSequenceNumber, PublishedSequence, EditorMessage, InputIdle));

    private static async Task RunPasteAsync(FileShortcutJob job, CancellationToken token, Func<Task<bool>> confirm, PasteDesktop desktop)
    {
        bool copyOnly = job.Action == "copy-image";
        var path = job.PublishedPath!;
        bool image = IsImage(path);
        if (copyOnly && !image) throw new Rejected("请先上传 PNG、JPEG 或 BMP 图片，再选择复制图片。");
        CheckDeadline();
        var window = copyOnly ? desktop.Window() : default;
        var editor = copyOnly ? default : desktop.Editor();
        if (!copyOnly && editor.Identity != job.Target) throw new Rejected(Refocus);
        var handle = editor.Handle;
        bool web = editor.WebFormat != 0;
        int format = web ? editor.WebFormat : image ? CfBitmap : CfFileDrop;
        CheckDeadline();

        // The claim authorizes reading the upload. Validate it before offering copy, without consuming the write grant.
        bool typePath = web && format == CfUnicodeText;
        if (web) path = LocalUpload(path);
        System.Windows.DataObject? data = null;
        try
        {
            if (!typePath) data = web ? UploadData(path, format) : ClipboardData(path);
        }
        catch (Rejected error) when (image && !copyOnly && !web)
        {
            throw new Rejected(error.Message + "请从「最近传输」定位并检查文件，修正后重新上传。", pasteUnavailable: true);
        }
        Recheck(image && !web);
        if (!copyOnly && !web)
        {
            var mode = desktop.Message(handle, EmGetTextMode, 0);
            Recheck(image);
            if (mode is not nint value || (value & 3) != 2) throw UnsupportedPaste(image);
        }
        if (!await confirm()) throw new Rejected("文件粘贴授权已失效，请重新连接远控并选择文件。");
        if (typePath)
        {
            // Codex accepts directed characters. Never replace the clipboard just to detect a change.
            var initial = desktop.ClipboardSequence();
            if (initial == 0) throw new Rejected("无法核对剪贴板状态，请从最近传输手动复制路径。");
            var text = job.SeparatePath ? " " + path : path;
            foreach (var character in text)
            {
                Recheck(false);
                if (initial != desktop.ClipboardSequence()) throw new Rejected("剪贴板已变化，已停止输入。请核对原输入框中的路径。");
                CheckDeadline();
                if (desktop.Message(handle, WmChar, character) is null)
                    throw new Rejected("路径输入已中断，请核对原输入框中的路径，避免重复粘贴。");
            }
            return;
        }
        Recheck(false);
        // The short-lived helper must finish rendering the formats before exiting or contacting another process.
        try { desktop.Publish(data!, true); }
        catch (ExternalException)
        {
            // Publication can fail after the data was set, while persisting the formats.
            throw new Rejected(copyOnly ? CopyUnconfirmed :
                "无法确认剪贴板写入结果，内容可能已复制。未请求粘贴，请先核对电脑剪贴板，再从接收目录手动添加附件。");
        }
        uint sequence;
        try
        {
            sequence = desktop.ClipboardSequence();
            if (sequence == 0) throw new Rejected(ClipboardChanged);
            CheckPublishedTarget();
        }
        catch (Exception error) when (copyOnly && error is Rejected or ExternalException or UnauthorizedAccessException or
            InvalidOperationException or ArgumentException) { throw new Rejected(CopyUnconfirmed); }
        if (copyOnly) return;
        if (web)
        {
            if (desktop.Message(handle, WmAppCommand, AppCommandPaste) is null or 0)
                throw new Rejected("浏览器未确认粘贴请求，请先核对附件，再从接收目录手动添加。");
            return;
        }
        var supported = desktop.Message(handle, EmCanPaste, format);
        CheckPublishedTarget();
        if (supported is null or 0)
            throw image ? new Rejected("图片已复制，编辑框未确认支持位图。请核对图片后手动粘贴或从接收目录添加附件。")
                : UnsupportedPaste(false);
        // Never request an arbitrary clipboard format or dispatch to a parent/container window.
        if (desktop.Message(handle, EmPasteSpecial, format) is null)
            throw new Rejected("编辑框没有响应，请先检查附件是否出现，再手动选择文件。");

        void CheckDeadline()
        {
            token.ThrowIfCancellationRequested();
            if (job.ExpiresAt <= DateTimeOffset.UtcNow) throw new Rejected(Refocus);
        }

        void Recheck(bool offerCopy)
        {
            var currentWindow = copyOnly ? desktop.Window() : default;
            var currentEditor = copyOnly ? default : desktop.Editor();
            CheckDeadline();
            if (copyOnly ? currentWindow != window : currentEditor.Handle != handle || currentEditor.WebFormat != editor.WebFormat)
                throw new Rejected(Refocus, !copyOnly && offerCopy);
            if (!copyOnly) RequireTarget((currentEditor.Identity, currentEditor.Handle), job.Target!, offerCopy);
            if (web && !desktop.InputIdle()) throw new Rejected(Refocus);
        }

        void CheckPublishedTarget()
        {
            // Format checks can outlive the original focus; UIA can in turn outlive the clipboard contents.
            if (sequence != desktop.PublishedSequence(format)) throw new Rejected(ClipboardChanged);
            Recheck(false);
            if (sequence != desktop.ClipboardSequence()) throw new Rejected(ClipboardChanged);
            CheckDeadline();
        }
    }

    private static uint PublishedSequence(int format)
    {
        // OleFlushClipboard releases the original IDataObject. Check ownership without reading any clipboard content.
        var sequence = GetClipboardSequenceNumber();
        var owner = GetClipboardOwner();
        if (sequence == 0 || owner == 0 || GetWindowThreadProcessId(owner, out int pid) == 0 || pid != Environment.ProcessId ||
            !IsClipboardFormatAvailable(format) ||
            format == CfBitmap && !IsClipboardFormatAvailable(System.Windows.DataFormats.GetDataFormat("PNG").Id)) return 0;
        return sequence == GetClipboardSequenceNumber() ? sequence : 0;
    }

    private static nint? EditorMessage(nint editor, uint message, nint value)
    {
        if (message is WmChar or WmAppCommand && GetForegroundWindow() != editor) throw new Rejected(Refocus);
        var wParam = message == WmAppCommand ? editor : value;
        var lParam = message == WmAppCommand ? value : message == WmChar ? 1 : 0;
        return SendMessageTimeout(editor, message, wParam, lParam, 0x22, 1200, out var result) != 0 ? result : null;
    }

    private static Rejected UnsupportedPaste(bool canCopyImage) =>
        new(NoTarget, canCopyImage, pasteUnavailable: !canCopyImage);

    private static void RequireTarget((string Identity, nint DirectHandle) editor, string target, bool canCopyImage)
    {
        if (editor.Identity != target) throw new Rejected(Refocus, canCopyImage);
        if (editor.DirectHandle == 0) throw UnsupportedPaste(canCopyImage);
    }

    private static (nint Handle, int Pid) OrdinaryWindow()
    {
        var window = Foreground();
        using var process = Process.GetProcessById(window.Pid);
        if (process.ProcessName.ToLowerInvariant() is "credentialuibroker" or "consent" or "logonui" or "winlogon" or
            "lockapp" or "securityhealthsystray" or "credentialui" or "useraccountbroker" or "securityhealthhost" or
            "credentialenrollmentmanager" or "microsoft.aad.brokerplugin" || ClassName(window.Handle) is "" or "#32770")
            throw new Rejected(UnsafeEditor);
        return window;
    }

    private static (string Identity, nint Handle, int WebFormat) CurrentEditor()
    {
        var window = OrdinaryWindow();
        using var process = Process.GetProcessById(window.Pid);
        var (focus, thread) = FocusedWindow(window.Handle, window.Pid);
        AutomationElement element;
        using (EditorProperties.Activate())
            element = AutomationElement.FocusedElement ?? throw new Rejected(Refocus);
        object Property(AutomationProperty property) => element.GetCachedPropertyValue(property, ignoreDefaultValue: true);
        int pid = window.Pid;
        var hwnd = Property(AutomationElement.NativeWindowHandleProperty) is int native ? (nint)native : 0;
        var className = ClassName(focus);
        var document = hwnd == 0 ? DocumentUnderWindow(element, focus, window.Handle, pid) : null;
        if (hwnd != 0 && hwnd != focus) throw new Rejected(Refocus);
        var runtimeId = element.GetRuntimeId();
        if (runtimeId is not { Length: > 0 }) throw new Rejected(Refocus);
        bool direct = DedicatedEditor(hwnd, focus, window.Handle, className, GetWindowLong(focus, -16)) &&
            runtimeId.SequenceEqual(AutomationElement.FromHandle(focus).GetRuntimeId());
        CheckEditor(pid, Property, () => element.TryGetCurrentPattern(TextPattern.Pattern, out var text)
            ? ((TextPattern)text).DocumentRange.GetAttributeValue(TextPattern.IsReadOnlyAttribute) : AutomationElement.NotSupported,
            () => direct && VisibleCenter(focus));
        int webFormat = document is null ? 0 : WebFormat(process, window.Handle, className, element);
        var identity = EditorIdentity(pid, process.StartTime.ToFileTimeUtc(), thread, window.Handle, focus, hwnd,
            webFormat == 0 ? className : WebIdentity(className, webFormat, document!), runtimeId);
        if (element.GetCurrentPropertyValue(AutomationElement.HasKeyboardFocusProperty, true) is not true || Foreground() != window ||
            FocusedWindow(window.Handle, pid) != (focus, thread) || ClassName(focus) != className) throw new Rejected(Refocus);
        // A RichEdit can change its protection during UIA calls without changing focus or identity.
        if (direct) RequireWritableStyle(GetWindowLong(focus, -16));
        return (identity, direct ? focus : webFormat != 0 ? window.Handle : 0, webFormat);
    }

    private static string EditorIdentity(int pid, long started, uint thread, nint window, nint focus, nint hwnd,
        string className, int[] runtimeId)
    {
        var identity = $"{pid}:{started}:{thread}:{window}:{focus}:{hwnd}:{className}:{string.Join(',', runtimeId)}";
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)));
    }

    // Read only identity, focus and protection metadata. UIA defaults must not stand in for a safety assertion.
    private static void CheckEditor(int pid, Func<AutomationProperty, object> property, Func<object> textReadOnly,
        Func<bool> nativeVisible)
    {
        if (property(AutomationElement.ProcessIdProperty) is not int actual || actual != pid ||
            property(AutomationElement.HasKeyboardFocusProperty) is not true || property(AutomationElement.IsEnabledProperty) is not true ||
            property(AutomationElement.IsPasswordProperty) is not false ||
            property(AutomationElement.ControlTypeProperty) is not ControlType type || type != ControlType.Edit && type != ControlType.Document)
            throw new Rejected(UnsafeEditor);
        // Win11 RichEdit50W can omit IsOffscreen. Only accept independent evidence from the exact editor HWND.
        var offscreen = property(AutomationElement.IsOffscreenProperty);
        if (offscreen is not false && (offscreen != AutomationElement.NotSupported || !nativeVisible()))
            throw new Rejected(UnsafeEditor);
        var readOnly = property(ValuePattern.IsReadOnlyProperty);
        if (readOnly == AutomationElement.NotSupported) readOnly = textReadOnly();
        if (readOnly is not false) throw new Rejected(UnsafeEditor);
    }

    private static bool VisibleCenter(nint editor)
    {
        if (!GetWindowRect(editor, out var r) || r.Left >= r.Right || r.Top >= r.Bottom) return false;
        var center = new System.Drawing.Point(r.Left + (r.Right - r.Left) / 2, r.Top + (r.Bottom - r.Top) / 2);
        return WindowFromPoint(center) == editor;
    }

    private static readonly CacheRequest ParentProperties = CreatePropertyRequest();
    private static readonly CacheRequest EditorProperties = CreatePropertyRequest(
        AutomationElement.HasKeyboardFocusProperty, AutomationElement.IsEnabledProperty,
        AutomationElement.IsPasswordProperty, AutomationElement.IsOffscreenProperty,
        AutomationElement.FrameworkIdProperty, AutomationElement.IsKeyboardFocusableProperty,
        AutomationElement.ClassNameProperty, ValuePattern.IsReadOnlyProperty);

    private static CacheRequest CreatePropertyRequest(params AutomationProperty[] extra)
    {
        var request = new CacheRequest { TreeFilter = Automation.RawViewCondition };
        request.Add(AutomationElement.ProcessIdProperty);
        request.Add(AutomationElement.ControlTypeProperty);
        request.Add(AutomationElement.NativeWindowHandleProperty);
        foreach (var property in extra) request.Add(property);
        return request;
    }

    // An address bar is also a Chrome Edit, but has no enclosing web document.
    private static int[]? DocumentUnderWindow(AutomationElement element, nint focus, nint window, int pid)
    {
        int[]? document = null;
        for (int i = 0; i < 48; i++)
        {
            // Batch metadata for this hop only. Never reuse a previous character's focus or ancestors.
            element = TreeWalker.RawViewWalker.GetParent(element, ParentProperties);
            if (element is null || element.Cached.ProcessId != pid) break;
            if (document is null && element.Cached.ControlType == ControlType.Document)
                document = element.GetRuntimeId();
            nint handle = element.Cached.NativeWindowHandle;
            if (handle == 0) continue;
            if (handle == focus || handle == window ||
                ClassName(handle) == "Chrome_RenderWidgetHostHWND" && GetAncestor(handle, 2) == window &&
                GetWindowThreadProcessId(handle, out int owner) != 0 && owner == pid && IsWindowVisible(handle))
                return document is { Length: > 0 } ? document : null;
            break;
        }
        throw new Rejected(Refocus);
    }

    private static bool DedicatedEditor(nint hwnd, nint focus, nint window, string className, int style)
    {
        if (className.Length == 0) throw new Rejected(UnsafeEditor);
        var name = className.ToUpperInvariant();
        bool rich = name is "RICHEDIT20A" or "RICHEDIT20W" or "RICHEDIT50W";
        bool native = rich || name is "EDIT" or "RICHEDIT" ||
            className.StartsWith("WindowsForms10.EDIT.", StringComparison.OrdinalIgnoreCase);
        if (native) RequireWritableStyle(style);
        return rich && hwnd == focus && focus != window;
    }

    private static void RequireWritableStyle(int style)
    {
        const int passwordOrReadOnly = 0x20 | 0x800;
        if (style == 0 || (style & passwordOrReadOnly) != 0) throw new Rejected(UnsafeEditor);
    }

    private static (nint Handle, uint Thread) FocusedWindow(nint window, int pid, string rejected = Refocus)
    {
        var info = new GuiThreadInfo { Size = Marshal.SizeOf<GuiThreadInfo>() };
        var thread = GetWindowThreadProcessId(window, out int owner);
        if (thread == 0 || owner != pid || !GetGUIThreadInfo(thread, ref info) || info.Active != window ||
            info.Focus == 0 || info.MenuOwner != 0 || info.Capture != 0 || info.MoveSize != 0 ||
            !IsWindowVisible(info.Focus) || !IsWindowEnabled(info.Focus) || GetAncestor(info.Focus, 2) != window ||
            GetWindowThreadProcessId(info.Focus, out int focused) != thread || focused != pid)
            throw new Rejected(rejected);
        return (info.Focus, thread);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct GuiThreadInfo
    {
        public int Size, Flags;
        public nint Active, Focus, Capture, MenuOwner, MoveSize, Caret;
        public int Left, Top, Right, Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WindowRect { public int Left, Top, Right, Bottom; }

    [DllImport("user32.dll")] private static extern bool GetWindowRect(nint handle, out WindowRect rect);
    [DllImport("user32.dll")] private static extern nint WindowFromPoint(System.Drawing.Point point);
    [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref GuiThreadInfo info);
    [DllImport("user32.dll")] private static extern uint GetClipboardSequenceNumber();
    [DllImport("user32.dll")] private static extern nint GetClipboardOwner();
    [DllImport("user32.dll")] private static extern bool IsClipboardFormatAvailable(int format);
    [DllImport("user32.dll")] private static extern bool IsWindowEnabled(nint handle);
    [DllImport("user32.dll")] private static extern nint GetAncestor(nint handle, uint flags);
    [DllImport("user32.dll", EntryPoint = "GetWindowLongW")] private static extern int GetWindowLong(nint handle, int index);
    [DllImport("user32.dll", EntryPoint = "SendMessageTimeoutW")]
    private static extern nint SendMessageTimeout(nint edit, uint message, nint wParam, nint lParam, uint flags, uint timeout, out nint result);
}
