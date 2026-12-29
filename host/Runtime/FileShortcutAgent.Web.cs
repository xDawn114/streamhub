using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Automation;

namespace StreamHub.Host.Runtime;

internal static partial class FileShortcutAgent
{
    private static string WebIdentity(string widget, int format, int[] document) =>
        $"{widget}:{format}:{string.Join(',', document)}";

    private static int WebFormat(Process process, nint window, string widget, AutomationElement editor)
    {
        if (ClassName(window) != "Chrome_WidgetWin_1" ||
            widget is not ("Chrome_WidgetWin_1" or "Chrome_RenderWidgetHostHWND") ||
            editor.Cached.FrameworkId != "Chrome" || editor.Cached.ControlType != ControlType.Edit ||
            !editor.Cached.IsKeyboardFocusable) return 0;

        var name = process.ProcessName.ToLowerInvariant();
        string? family = null;
        if (name is "chatgpt" or "codex")
        {
            var value = new StringBuilder(128);
            int length = value.Capacity;
            if (GetPackageFamilyName(process.Handle, ref length, value) == 0) family = value.ToString();
        }
        return ApplicationFormat(name, family, editor.Cached.ClassName);
    }

    private static int ApplicationFormat(string executable, string? family, string editorClass)
    {
        // The packaged Codex UI can run as ChatGPT.exe. A name or a window title alone is not an identity.
        if (executable is "chatgpt" or "codex" && family == "OpenAI.Codex_2p2nqsd0c76g0" &&
            !editorClass.Contains("xterm", StringComparison.OrdinalIgnoreCase)) return CfUnicodeText;
        return executable is "chrome" or "msedge" ? CfFileDrop : 0;
    }

    private static bool InputIdle()
    {
        ReadOnlySpan<int> keys = [0x01, 0x02, 0x04, 0x10, 0x11, 0x12, 0x5b, 0x5c];
        foreach (int key in keys)
            if (GetAsyncKeyState(key) < 0) return false;
        return true;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern int GetPackageFamilyName(nint process, ref int length, StringBuilder family);
    [DllImport("user32.dll")] private static extern short GetAsyncKeyState(int key);
}
