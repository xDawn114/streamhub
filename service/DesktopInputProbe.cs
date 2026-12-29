using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

/// <summary>Bounded, process-authenticated helper; no credentials in arguments, files or logs.</summary>
internal static class DesktopInputProbe
{
    private const string Prefix = "StreamHub.DesktopInput.";
    private const uint StatusDesktopAccess = 0x0083;
    // Winlogon SendInput also requires DESKTOP_JOURNALPLAYBACK on the thread's desktop handle.
    private const uint FillDesktopAccess = StatusDesktopAccess | 0x0020;
    private sealed record Operation(string Action, string? Password = null, bool Submit = false);
    private sealed record Answer(DesktopInputState Desktop, LoginInputResult Login, string? Diagnostic = null);
    public static bool ValidPipe(string name) => name.StartsWith(Prefix, StringComparison.Ordinal) &&
        name.Length == Prefix.Length + 32 && Guid.TryParseExact(name[Prefix.Length..], "N", out _);

    internal static async Task<(DesktopInputState Desktop, LoginInputResult Login)> RequestAsync(
        string root, bool interactive, string ownerSid, string? password, bool submit, CancellationToken token,
        Action<string>? trace = null)
    {
        // Do not enable secure-desktop injection from an unelevated interactive/debug host.
        var action = password is null ? "status" : "fill";
        var clock = Stopwatch.StartNew();
        var stage = "launch";
        int? exitCode = null;
        string? diagnostic = null;
        void TraceTransport(string? error = null) => trace?.Invoke(
            $"action={action} transport={stage} exitCode={exitCode?.ToString() ?? "-"}{error} elapsedMs={clock.ElapsedMilliseconds}");
        if (interactive)
        {
            stage = "interactive";
            TraceTransport();
            return (new(), new("unavailable"));
        }
        if (password is not null) DesktopInputPolicy.ValidatePassword(password);
        string pipeName = Prefix + Guid.NewGuid().ToString("N");
        using var pipe = new NamedPipeServerStream(pipeName, PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(3));
        try
        {
            using var helper = SessionLauncher.Start(Path.Combine(root, "service", "InPalm.Service.exe"),
                ["--desktop-input", pipeName, Environment.ProcessId.ToString(), ownerSid], root, false);
            try
            {
                stage = "pipe-connect";
                await pipe.WaitForConnectionAsync(timeout.Token);
                stage = "pipe-peer";
                if (!GetNamedPipeClientProcessId(pipe.SafePipeHandle, out uint client) || client != helper.Process.Id)
                    throw new InvalidOperationException("桌面输入助手身份校验失败。");
                stage = "pipe-write";
                await WriteAsync(pipe, new Operation(action, password, submit), timeout.Token);
                stage = "pipe-read";
                var answer = await ReadAsync<Answer>(pipe, timeout.Token);
                diagnostic = answer.Diagnostic;
                stage = "helper-exit";
                await helper.Process.WaitForExitAsync(timeout.Token);
                exitCode = helper.ExitCode;
                if (exitCode != 0 || helper.SessionId != SessionLauncher.ActiveSession)
                    throw new InvalidOperationException("电脑登录会话已切换，请重新连接。");
                trace?.Invoke(diagnostic ?? $"action={action} transport=no-diagnostic elapsedMs={clock.ElapsedMilliseconds}");
                return (answer.Desktop, answer.Login);
            }
            finally
            {
                if (exitCode is null && !helper.Running && helper.TryGetExitCode(out var observedExit)) exitCode = observedExit;
                try { if (helper.Running) helper.Process.Kill(true); } catch (InvalidOperationException) { }
            }
        }
        catch (Exception ex)
        {
            TraceTransport($" transport-ex={ExceptionCode(ex)}");
            throw;
        }
    }

    internal static string ExceptionCode(Exception ex) => $"{ex.GetType().Name}:0x{ex.HResult:X8}";

    internal static string SubmitDiagnostic(LoginInputResult login, bool autoSubmit, bool focusLost)
    {
        if (!login.Filled) return "";
        // Neither a focus change after the last digit nor sending Enter confirms Windows sign-in.
        string enter = !autoSubmit ? "not-requested" : login.Submitted ? "sent" :
            focusLost ? "skipped-focus-lost" : "send-failed";
        return $" submitMode={(autoSubmit ? "auto" : "manual")} enter={enter} loginResult=unknown";
    }

    private sealed class InputDiagnostic(string action)
    {
        private readonly Stopwatch _clock = Stopwatch.StartNew();
        public uint? Session, FgPid, UiaPid;
        public int? OpenDeskErr, SetDeskErr, CtrlType, SendErr;
        public bool? SameUser, Locked, OpenDeskOk, SetDeskOk, FgHwnd, UiaOk, IsPwd, HasFocus, SecureDesktop, TrustedLogon;
        public bool CanFill, KeyFocusLost;
        public long? FocusMs;
        public string? DeskName, FgExe, MmErr, UiaErr, ClassName;
        public string? Stage = action == "fill" ? "pre-focus" : null;
        private bool? _helperSystem;
        private int? _helperSession;
        private string? _threadDesktop, _windowStation, _inputDesktop, _inputContextError;
        private DesktopInputTokenDiagnostic? _tokens;

        public void SampleFirstInputTokens()
        {
            GetWindowThreadProcessId(GetForegroundWindow(), out uint targetPid);
            _tokens = DesktopInputTokenDiagnostic.Read(targetPid != 0 && targetPid == FgPid ? targetPid : null);
        }

        public void ReadRejectedInputContext()
        {
            // Keep these queries after a rejected batch so diagnostics cannot delay input.
            try
            {
                ReadWindowStationAndInputDesktop();
                using var identity = WindowsIdentity.GetCurrent();
                _helperSystem = identity.IsSystem;
                using var process = Process.GetCurrentProcess();
                _helperSession = process.SessionId;
                var desktop = GetThreadDesktop(GetCurrentThreadId());
                var name = new StringBuilder(128);
                if (desktop != IntPtr.Zero && GetUserObjectInformation(desktop, 2, name, name.Capacity * 2, out _))
                    _threadDesktop = name.ToString().ToLowerInvariant() switch
                    {
                        "winlogon" => "winlogon",
                        "default" => "default",
                        _ => "other"
                    };
                if (_threadDesktop == "winlogon") _tokens?.ReadDesktopDacl("Winlogon");
            }
            catch (Exception ex) { _inputContextError = ExceptionCode(ex); }
        }

        private void ReadWindowStationAndInputDesktop()
        {
            const uint desktopReadObjects = 0x0001;
            var station = GetProcessWindowStation();
            _windowStation = station == IntPtr.Zero ? $"error({Marshal.GetLastWin32Error()})" : ReadDesktopObjectName(station) switch
            {
                "winsta0" => "winsta0",
                string name when name.StartsWith("service-", StringComparison.Ordinal) => "service",
                null => "unavailable",
                _ => "other"
            };

            var input = OpenInputDesktop(0, false, desktopReadObjects);
            if (input == IntPtr.Zero)
            {
                _inputDesktop = $"error({Marshal.GetLastWin32Error()})";
                return;
            }

            try
            {
                _inputDesktop = ReadDesktopObjectName(input) switch
                {
                    "winlogon" => "winlogon",
                    "default" => "default",
                    null => "unavailable",
                    _ => "other"
                };
            }
            finally { CloseDesktop(input); }
        }

        private static string? ReadDesktopObjectName(IntPtr handle)
        {
            const int objectName = 2;
            var name = new StringBuilder(128);
            return GetUserObjectInformation(handle, objectName, name, name.Capacity * 2, out _)
                ? name.ToString().ToLowerInvariant() : null;
        }

        public void ReadControlMetadata(IUIAutomationElement element)
        {
            // The extra UIA properties are optional; their availability is not a policy gate.
            try
            {
                element.GetCurrentPropertyValue(30003, out object type);
                CtrlType = type is int value ? value : null;
                element.GetCurrentPropertyValue(30012, out object cls);
                ClassName = SafeToken(cls as string);
            }
            catch (Exception ex) { UiaErr = ExceptionCode(ex); }
        }

        public string Format(string? detail = null) =>
            $"action={action} session={Value(Session)} sameUser={Value(SameUser)} locked={Value(Locked)} " +
            $"openDeskOk={Value(OpenDeskOk)} openDeskErr={Value(OpenDeskErr)} setDeskOk={Value(SetDeskOk)} setDeskErr={Value(SetDeskErr)} deskName={DeskName ?? "-"} " +
            $"fgHwnd={Value(FgHwnd)} fgPid={Value(FgPid)} fgExe={FgExe ?? "-"} mmErr={MmErr ?? "-"} uiaOk={Value(UiaOk)} uiaErr={UiaErr ?? "-"} " +
            $"ctrlType={Value(CtrlType)} cls={ClassName ?? "-"} uiaPid={Value(UiaPid)} isPwd={Value(IsPwd)} hasFocus={Value(HasFocus)} " +
            $"secureDesktop={Value(SecureDesktop)} trustedLogon={Value(TrustedLogon)} canFill={Value<bool>(CanFill)}" +
            (Stage is null ? "" : $" stage={Stage} sendErr={Value(SendErr)} keyFocusLost={Value<bool>(KeyFocusLost)}") +
            (Stage != "clear-keys" || SendErr is null ? "" :
                $" helperSystem={Value(_helperSystem)} helperSession={Value(_helperSession)} threadDesk={_threadDesktop ?? "-"}" +
                $" winsta={_windowStation ?? "-"} inputDesk={_inputDesktop ?? "-"} inputContextEx={_inputContextError ?? "-"}{_tokens?.Format()}") +
            // Keep volatile timings last so they do not defeat host-side deduplication.
            $"{detail} elapsedMs={_clock.ElapsedMilliseconds} focusMs={Value(FocusMs)}";

        private static string Value<T>(T? value) where T : struct => value switch
        {
            true => "true",
            false => "false",
            _ => value?.ToString() ?? "-"
        };
    }

    private static string SafeToken(string? value)
    {
        if (string.IsNullOrEmpty(value)) return "-";
        return new string(value.Take(48).Select(c => char.IsAsciiLetterOrDigit(c) || c is '-' or '_' or '.' ? c : '_').ToArray());
    }

    private static string ImageToken(string? path) => SafeToken(Path.GetFileName(path));

    private static string ReadProcessImageToken(uint processId)
    {
        const uint queryLimitedInformation = 0x1000;
        using var process = OpenProcess(queryLimitedInformation, false, processId);
        if (process.IsInvalid) return "-";
        var path = new StringBuilder(1024);
        int length = path.Capacity;
        return QueryFullProcessImageName(process, 0, path, ref length) ? ImageToken(path.ToString()) : "-";
    }

    internal static async Task RunHelperAsync(string pipeName, int serverId, string ownerSid)
    {
        if (!ValidPipe(pipeName) || serverId <= 0 || !WindowsIdentity.GetCurrent().IsSystem)
            throw new InvalidOperationException("桌面输入助手参数无效。");
        _ = new SecurityIdentifier(ownerSid);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
        using var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.InOut,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        await pipe.ConnectAsync(timeout.Token);
        if (!GetNamedPipeServerProcessId(pipe.SafePipeHandle, out uint actual) || actual != serverId)
            throw new InvalidOperationException("桌面输入服务身份校验失败。");
        var operation = await ReadAsync<Operation>(pipe, timeout.Token);
        if (operation.Action is not ("status" or "fill")) throw new ArgumentException("桌面操作无效。");
        if (operation.Action == "fill") DesktopInputPolicy.ValidatePassword(operation.Password);
        Answer? answer = null;
        // .NET initializes COM before entering a new STA callback; its desktop
        // association makes SetThreadDesktop fail with ERROR_BUSY, even when
        // both desktop handles refer to Default. A dedicated MTA can attach
        // first and is also supported by the UI Automation client.
        // Never call SwitchDesktop or change the user's foreground window.
        var thread = new Thread(() =>
        {
            var diagnostic = new InputDiagnostic(operation.Action);
            try { answer = Inspect(ownerSid, operation, diagnostic); }
            catch (Exception ex)
            {
                answer = new(new(), new("unavailable"), diagnostic.Format($" inspect-ex={ExceptionCode(ex)}"));
            }
        }) { IsBackground = true };
        thread.SetApartmentState(ApartmentState.MTA); thread.Start();
        if (!thread.Join(TimeSpan.FromSeconds(2))) throw new TimeoutException("读取登录界面超时。");
        await WriteAsync(pipe, answer ?? new(new(), new("unavailable")), timeout.Token);
    }

    private static Answer Inspect(string ownerSid, Operation operation, InputDiagnostic diagnostic)
    {
        Answer Finish(DesktopInputState state, LoginInputResult login) =>
            new(state, login, diagnostic.Format(SubmitDiagnostic(login, operation.Submit, diagnostic.KeyFocusLost)));
        SetThreadDpiAwarenessContext(new IntPtr(-4)); // Physical pixels, matching the captured primary output.
        var session = SessionLauncher.ActiveSession;
        diagnostic.Session = session;
        bool known = TryLocked(session, ownerSid, out bool locked, out bool sameUser);
        diagnostic.SameUser = sameUser;
        diagnostic.Locked = known ? locked : null;
        if (!known) return Finish(new(), new("unavailable"));
        // Session lock and credential focus are independent. Preserve verified lock state for touch routing.
        IntPtr desktop = OpenInputDesktop(0, false,
            operation.Action == "fill" ? FillDesktopAccess : StatusDesktopAccess);
        diagnostic.OpenDeskOk = desktop != IntPtr.Zero;
        if (desktop == IntPtr.Zero)
        {
            diagnostic.OpenDeskErr = Marshal.GetLastWin32Error();
            return Finish(new(true, locked, false, []), new("unavailable"));
        }
        try
        {
            diagnostic.SetDeskOk = SetThreadDesktop(desktop);
            if (diagnostic.SetDeskOk == false)
            {
                diagnostic.SetDeskErr = Marshal.GetLastWin32Error();
                return Finish(new(true, locked, false, []), new("unavailable"));
            }
            var name = new StringBuilder(128);
            GetUserObjectInformation(desktop, 2, name, name.Capacity * 2, out _);
            var deskName = name.ToString();
            diagnostic.DeskName = SafeToken(deskName);
            bool secure = string.Equals(deskName, "winlogon", StringComparison.OrdinalIgnoreCase);
            diagnostic.SecureDesktop = secure;
            if (!locked)
                return Finish(new(true, false, false, CaptionRegions(), TaskbarRegions()), new("unlocked"));
            bool focused = secure && PasswordFocused(ownerSid, diagnostic);
            var state = new DesktopInputState(true, true, focused, []);
            if (operation.Action != "fill") return Finish(state, new("status"));
            if (!focused) return Finish(state, new("not-ready"));
            diagnostic.SampleFirstInputTokens();
            // Confirm focus and the current owner again immediately before every input batch.
            // No clipboard, WM_SETTEXT, credential-provider bypass or account authentication API.
            if (!PasswordFocused(ownerSid))
            {
                diagnostic.KeyFocusLost = true;
                return Finish(state, new("not-ready"));
            }
            diagnostic.Stage = "clear-keys";
            if (!SendKeys([Key(0x11), Key(0x41), Key(0x41, 2), Key(0x11, 2), Key(0x08), Key(0x08, 2)], diagnostic))
            {
                diagnostic.ReadRejectedInputContext();
                return Finish(state, new("stopped"));
            }
            diagnostic.Stage = "char-loop";
            foreach (char c in operation.Password!)
                if (!SafeKeys(ownerSid, [Key(c, 4, true), Key(c, 6, true)], diagnostic)) return Finish(state, new("stopped"));
            diagnostic.Stage = "submit";
            bool submitted = operation.Submit && SafeKeys(ownerSid, [Key(0x0D), Key(0x0D, 2)], diagnostic);
            if (!operation.Submit || submitted) diagnostic.Stage = "done";
            return Finish(state, new("filled", true, submitted));
        }
        finally { CloseDesktop(desktop); }
    }

    private static bool SafeKeys(string ownerSid, Input[] inputs, InputDiagnostic diagnostic)
    {
        // Do not collect metadata or timing for individual characters.
        if (PasswordFocused(ownerSid)) return SendKeys(inputs, diagnostic);
        diagnostic.KeyFocusLost = true;
        return false;
    }

    private static bool SendKeys(Input[] inputs, InputDiagnostic diagnostic)
    {
        if (SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<Input>()) == inputs.Length) return true;
        diagnostic.SendErr = Marshal.GetLastWin32Error();
        return false;
    }

    private static bool PasswordFocused(string ownerSid, InputDiagnostic? diagnostic = null)
    {
        var start = diagnostic is null ? 0 : Stopwatch.GetTimestamp();
        IUIAutomation? automation = null;
        IUIAutomationElement? element = null;
        try
        {
            bool known = TryLocked(SessionLauncher.ActiveSession, ownerSid, out bool locked, out bool sameUser);
            if (diagnostic is not null)
            {
                diagnostic.SameUser = sameUser;
                diagnostic.Locked = known ? locked : null;
            }
            if (!known || !locked) return false;
            // Also verify the foreground belongs to Windows LogonUI, rather than a UAC prompt or app.
            IntPtr window = GetForegroundWindow(); GetWindowThreadProcessId(window, out uint foregroundId);
            if (diagnostic is not null)
            {
                diagnostic.FgHwnd = window != IntPtr.Zero;
                diagnostic.FgPid = foregroundId;
            }
            bool trusted = TrustedLogon(foregroundId, diagnostic);
            if (diagnostic is not null) diagnostic.TrustedLogon = trusted;
            if (!trusted) return false;
            automation = (IUIAutomation)new CUIAutomation();
            automation.GetFocusedElement(out element);
            if (diagnostic is not null) diagnostic.UiaOk = element is not null;
            if (element is null) return false;
            element.GetCurrentPropertyValue(30002, out object process);
            element.GetCurrentPropertyValue(30019, out object password);
            element.GetCurrentPropertyValue(30008, out object focus);
            bool secure = IsSecureDesktop();
            uint uiaPid = Convert.ToUInt32(process);
            bool trustedFocus = uiaPid == foregroundId && TrustedLogon(foregroundId);
            bool canFill = DesktopInputPolicy.CanFill(true, true, secure, trustedFocus, password is true, focus is true);
            if (diagnostic is not null)
            {
                diagnostic.SecureDesktop = secure;
                diagnostic.UiaPid = uiaPid;
                diagnostic.IsPwd = password is true;
                diagnostic.HasFocus = focus is true;
                diagnostic.TrustedLogon = trustedFocus;
                diagnostic.CanFill = canFill;
                diagnostic.ReadControlMetadata(element);
            }
            return canFill;
        }
        catch (Exception ex) when (diagnostic is not null)
        {
            if (automation is null || element is null) diagnostic.UiaOk = false;
            diagnostic.UiaErr = ExceptionCode(ex);
            throw;
        }
        finally
        {
            if (diagnostic is not null) diagnostic.FocusMs = (long)Stopwatch.GetElapsedTime(start).TotalMilliseconds;
            if (element is not null) Marshal.FinalReleaseComObject(element);
            if (automation is not null) Marshal.FinalReleaseComObject(automation);
        }
    }

    private static bool IsSecureDesktop()
    {
        IntPtr desktop=OpenInputDesktop(0,false,1);
        if(desktop==IntPtr.Zero)return false;
        try {
            var name = new StringBuilder(128);
            return GetUserObjectInformation(desktop, 2, name, name.Capacity * 2, out _) &&
                string.Equals(name.ToString(), "winlogon", StringComparison.OrdinalIgnoreCase);
        } finally {CloseDesktop(desktop);}
    }
    private static bool TrustedLogon(uint processId, InputDiagnostic? diagnostic = null) => IsSystemImage(
        processId, SessionLauncher.ActiveSession, Path.Combine(Environment.SystemDirectory, "LogonUI.exe"), diagnostic);

    private static bool IsSystemImage(uint processId, uint session, string path, InputDiagnostic? diagnostic)
    {
        try
        {
            using var process = Process.GetProcessById((int)processId);
            if (process.SessionId != session) return false;
            var imagePath = process.MainModule?.FileName;
            if (diagnostic is not null) diagnostic.FgExe = ImageToken(imagePath);
            return string.Equals(imagePath, path, StringComparison.OrdinalIgnoreCase);
        }
        catch (Win32Exception ex)
        {
            if (diagnostic is not null)
            {
                diagnostic.MmErr = $"0x{ex.HResult:X8}";
                // This fallback supplies a log label only, never evidence of a trusted process.
                diagnostic.FgExe = ReadProcessImageToken(processId);
            }
            return false;
        }
        catch (Exception e) when (e is InvalidOperationException or ArgumentException) { return false; }
    }

    private static bool TryLocked(uint session, string ownerSid, out bool locked, out bool sameUser)
    {
        locked = sameUser = false;
        if (session == uint.MaxValue || !WTSQueryUserToken(session, out IntPtr token)) return false;
        try { using var identity = new WindowsIdentity(token); if (identity.User?.Value != ownerSid) return false; }
        finally { CloseHandle(token); }
        sameUser = true;
        bool? state = ReadSessionLock(session);
        locked = state == true;
        return state.HasValue;
    }

    internal static bool? ReadSessionLock(uint session)
    {
        if (session == uint.MaxValue || !WTSQuerySessionInformation(IntPtr.Zero, session, 25, out IntPtr data, out uint bytes)) return null;
        try
        {
            // WTSINFOEX level 1: DWORD level, 8-byte-aligned union, session/state/flags.
            if (bytes < 20 || Marshal.ReadInt32(data) != 1 || (uint)Marshal.ReadInt32(data, 8) != session ||
                Marshal.ReadInt32(data, 12) != 0) return null;
            return Marshal.ReadInt32(data, 16) switch { 0 => true, 1 => false, _ => null };
        }
        finally { WTSFreeMemory(data); }
    }

    private static DesktopHitRegion[] CaptionRegions()
    {
        int width = GetSystemMetrics(0), height = GetSystemMetrics(1);
        if(width<=0 || height<=0)return [];
        // The foreground window is not necessarily the only window the
        // receiver can touch. It can also be a custom-framed app that does
        // not return TITLEBARINFOEX button rectangles, so inspect visible
        // top-level windows in z-order and keep a narrow fallback band.
        var candidates = new List<IntPtr>();
        var foreground = GetForegroundWindow();
        if (IsCaptionCandidate(foreground, width, height)) candidates.Add(foreground);
        EnumWindows((window, _) => {
            if (window != foreground && IsCaptionCandidate(window, width, height)) candidates.Add(window);
            return candidates.Count < 16;
        }, IntPtr.Zero);

        var regions = new List<DesktopHitRegion>();
        var budget = Stopwatch.StartNew();
        foreach (var window in candidates)
        {
            AddMeasuredCaptionRegions(window, width, height, regions);
            // Limit the fallback to the top-right caption-button band rather
            // than the old whole-window fallback, which could turn arbitrary
            // native touch input into a mouse click.
            if (regions.Count < 32) AddCaptionButtonBand(window, width, height, regions);
            if (regions.Count >= 32 || budget.ElapsedMilliseconds >= 600) break;
        }
        return regions.Take(32).ToArray();
    }

    private static DesktopHitRegion[] TaskbarRegions()
    {
        int width = GetSystemMetrics(0), height = GetSystemMetrics(1);
        var window = FindWindow("Shell_TrayWnd", null);
        if (width <= 0 || height <= 0 || window == IntPtr.Zero || !IsWindowVisible(window) ||
            !GetWindowRect(window, out var bounds)) return [];
        var regions = new List<DesktopHitRegion>();
        AddRegion(bounds, width, height, regions);
        return regions.ToArray();
    }

    private static bool IsCaptionCandidate(IntPtr window, int screenWidth, int screenHeight)
    {
        if (window == IntPtr.Zero || !IsWindowVisible(window) || IsIconic(window) || GetWindow(window, GW_OWNER) != IntPtr.Zero)
            return false;
        if (!GetWindowRect(window, out var rect) || rect.Right <= 0 || rect.Bottom <= 0 ||
            rect.Left >= screenWidth || rect.Top >= screenHeight) return false;
        return true;
    }

    private static void AddMeasuredCaptionRegions(IntPtr window, int screenWidth, int screenHeight,
        List<DesktopHitRegion> regions)
    {
        var bar = new TitleBarInfo {
            Size = (uint)Marshal.SizeOf<TitleBarInfo>(), States = new uint[6], Rects = new Rect[6]
        };
        if (SendMessageTimeout(window, 0x33F, IntPtr.Zero, ref bar, 0x0002, 40, out _) == IntPtr.Zero)
            return;
        // Win32 reserves indexes 0/1 in rgrect; 2/3/5 are minimize/maximize/close.
        // Custom-framed apps may leave these rectangles empty or omit minimize.
        foreach (int index in new[] { 2, 3, 5 })
        {
            if (bar.States is null || bar.Rects is null || index >= bar.States.Length || index >= bar.Rects.Length ||
                (bar.States[index] & 0x18001) != 0) continue;
            AddRegion(bar.Rects[index], screenWidth, screenHeight, regions);
        }
    }

    private static void AddCaptionButtonBand(IntPtr window, int screenWidth, int screenHeight,
        List<DesktopHitRegion> regions)
    {
        if (!GetWindowRect(window, out var rect)) return;
        // Keep compositor-provided bounds too; custom Electron title bars can
        // report a smaller system button group than the one they actually draw.
        if (DwmGetWindowAttribute(window, 5, out Rect buttons, Marshal.SizeOf<Rect>()) == 0 &&
            buttons.Right > buttons.Left && buttons.Bottom > buttons.Top)
        {
            AddRegion(new Rect { Left = rect.Left + buttons.Left, Top = rect.Top + buttons.Top,
                Right = rect.Left + buttons.Right, Bottom = rect.Top + buttons.Bottom },
                screenWidth, screenHeight, regions);
        }
        // SM_CXSIZE is the caption icon size, not the width of a caption button.
        // Modern Windows/Electron buttons occupy 46 logical pixels each. Scale
        // that minimum per window so the leftmost (minimize) button is covered.
        uint dpi = GetDpiForWindow(window);
        if (dpi == 0) dpi = 96;
        int buttonWidth = Math.Max((int)Math.Ceiling(46d * dpi / 96), GetSystemMetricsForDpi(30, dpi));
        int buttonHeight = Math.Max((int)Math.Ceiling(32d * dpi / 96), GetSystemMetricsForDpi(31, dpi));
        int bandWidth = buttonWidth * 3;
        int bandHeight = buttonHeight + Math.Max(4, GetSystemMetricsForDpi(33, dpi));
        var band = new Rect {
            Left = rect.Right - bandWidth, Top = rect.Top,
            Right = rect.Right, Bottom = rect.Top + bandHeight
        };
        AddRegion(band, screenWidth, screenHeight, regions);
    }

    private static void AddRegion(Rect rect, int screenWidth, int screenHeight, List<DesktopHitRegion> regions)
    {
        int left = Math.Max(0, rect.Left), top = Math.Max(0, rect.Top);
        int right = Math.Min(screenWidth, rect.Right), bottom = Math.Min(screenHeight, rect.Bottom);
        if (right <= left || bottom <= top) return;
        regions.Add(new((double)left / screenWidth, (double)top / screenHeight,
            (double)right / screenWidth, (double)bottom / screenHeight));
    }

    private static async Task WriteAsync<T>(Stream stream, T value, CancellationToken token)
    {
        byte[] body = JsonSerializer.SerializeToUtf8Bytes(value, RuntimeProtocol.JsonOptions);
        try
        {
            await stream.WriteAsync(BitConverter.GetBytes(body.Length), token);
            await stream.WriteAsync(body, token); await stream.FlushAsync(token);
        }
        finally { System.Security.Cryptography.CryptographicOperations.ZeroMemory(body); }
    }
    private static async Task<T> ReadAsync<T>(Stream stream, CancellationToken token)
    {
        byte[] size = new byte[4]; await stream.ReadExactlyAsync(size, token);
        // 32 normalized regions can exceed 4 KiB when serialized as doubles.
        int length = BitConverter.ToInt32(size); if (length is <= 0 or > 16384) throw new IOException("桌面助手数据无效。");
        byte[] body = new byte[length];
        try { await stream.ReadExactlyAsync(body, token); return JsonSerializer.Deserialize<T>(body, RuntimeProtocol.JsonOptions) ?? throw new IOException("桌面助手返回为空。"); }
        finally { System.Security.Cryptography.CryptographicOperations.ZeroMemory(body); }
    }

    [StructLayout(LayoutKind.Sequential)] private struct Rect { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] private struct TitleBarInfo {
        public uint Size;public Rect Title;
        [MarshalAs(UnmanagedType.ByValArray,SizeConst=6)] public uint[] States;
        [MarshalAs(UnmanagedType.ByValArray,SizeConst=6)] public Rect[] Rects;
    }
    [StructLayout(LayoutKind.Sequential)] private struct KeyboardInput { public ushort Vk, Scan; public uint Flags, Time; public UIntPtr Extra; }
    [StructLayout(LayoutKind.Explicit)] private struct InputUnion { [FieldOffset(0)] public KeyboardInput Keyboard; [FieldOffset(0)] public MouseInput Mouse; }
    [StructLayout(LayoutKind.Sequential)] private struct MouseInput { public int X, Y; public uint Data, Flags, Time; public UIntPtr Extra; }
    [StructLayout(LayoutKind.Sequential)] private struct Input { public uint Type; public InputUnion Data; }
    private static Input Key(int key, uint flags = 0, bool unicode = false) => new() { Type = 1, Data = new() {
        Keyboard = new() { Vk = unicode ? (ushort)0 : (ushort)key, Scan = unicode ? (ushort)key : (ushort)0, Flags = flags } } };
    [ComImport, Guid("FF48DBA4-60EF-4201-AA87-54103EEF594E")] private class CUIAutomation { }
    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("30CBE57D-D9D0-452A-AB13-7AC5AC4825EE")]
    private interface IUIAutomation
    {
        void CompareElements(IntPtr a, IntPtr b, out int same);
        void CompareRuntimeIds(IntPtr a, IntPtr b, out int same);
        void GetRootElement(out IUIAutomationElement element);
        void ElementFromHandle(IntPtr window, out IUIAutomationElement element);
        void ElementFromPoint(long point, out IUIAutomationElement element);
        void GetFocusedElement(out IUIAutomationElement element);
    }
    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("D22108AA-8AC5-49A5-837B-37BBB3D7591E")]
    private interface IUIAutomationElement
    {
        void SetFocus(); void GetRuntimeId(out IntPtr id);
        void FindFirst(int scope, IntPtr condition, out IntPtr element);
        void FindAll(int scope, IntPtr condition, out IntPtr elements);
        void FindFirstBuildCache(int scope, IntPtr condition, IntPtr cache, out IntPtr element);
        void FindAllBuildCache(int scope, IntPtr condition, IntPtr cache, out IntPtr elements);
        void BuildUpdatedCache(IntPtr cache, out IntPtr element);
        void GetCurrentPropertyValue(int property, [MarshalAs(UnmanagedType.Struct)] out object value);
    }
    [DllImport("kernel32.dll", SetLastError = true)] private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint id);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern bool GetNamedPipeServerProcessId(SafePipeHandle pipe, out uint id);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern SafeProcessHandle OpenProcess(uint access, bool inherit, uint processId);
    [DllImport("kernel32.dll", EntryPoint = "QueryFullProcessImageNameW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool QueryFullProcessImageName(SafeProcessHandle process, int flags, StringBuilder name, ref int size);
    [DllImport("wtsapi32.dll", SetLastError = true)] private static extern bool WTSQueryUserToken(uint session, out IntPtr token);
    [DllImport("wtsapi32.dll", EntryPoint = "WTSQuerySessionInformationW", SetLastError = true)] private static extern bool WTSQuerySessionInformation(IntPtr server, uint session, int info, out IntPtr data, out uint bytes);
    [DllImport("wtsapi32.dll")] private static extern void WTSFreeMemory(IntPtr data);
    [DllImport("kernel32.dll")] private static extern bool CloseHandle(IntPtr handle);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll", SetLastError = true)] private static extern IntPtr OpenInputDesktop(uint flags, bool inherit, uint access);
    [DllImport("user32.dll")] private static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool SetThreadDesktop(IntPtr desktop);
    [DllImport("user32.dll")] private static extern IntPtr GetThreadDesktop(uint thread);
    [DllImport("user32.dll", SetLastError = true)] private static extern IntPtr GetProcessWindowStation();
    [DllImport("user32.dll", EntryPoint = "GetUserObjectInformationW", CharSet = CharSet.Unicode)] private static extern bool GetUserObjectInformation(IntPtr handle, int index, StringBuilder value, int bytes, out int needed);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern IntPtr FindWindow(string className, string? windowName);
    [DllImport("user32.dll")] private static extern bool IsIconic(IntPtr window);
    [DllImport("user32.dll")] private static extern IntPtr GetWindow(IntPtr window, uint command);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool EnumWindows(EnumWindowsProc callback, IntPtr data);
    [DllImport("user32.dll")] private static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll")] private static extern int GetSystemMetricsForDpi(int index, uint dpi);
    [DllImport("user32.dll")] private static extern uint GetDpiForWindow(IntPtr window);
    [DllImport("user32.dll")] private static extern bool GetWindowRect(IntPtr window, out Rect rect);
    [DllImport("user32.dll",EntryPoint="SendMessageTimeoutW")] private static extern IntPtr SendMessageTimeout(IntPtr window,uint message,IntPtr wParam,ref TitleBarInfo bar,uint flags,uint timeout,out UIntPtr result);
    [DllImport("dwmapi.dll")] private static extern int DwmGetWindowAttribute(IntPtr window, int attribute, out Rect rect, int bytes);
    [DllImport("user32.dll", SetLastError = true)] private static extern uint SendInput(uint count, Input[] inputs, int size);
    private const uint GW_OWNER = 4;
    private delegate bool EnumWindowsProc(IntPtr window, IntPtr data);
}
