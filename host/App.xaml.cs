using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Threading;
using System.Windows;
using StreamHub.Host.Runtime;
using Forms = System.Windows.Forms;
using Drawing = System.Drawing;

namespace StreamHub.Host;

public partial class App : System.Windows.Application
{
    private Forms.NotifyIcon? _tray;
    private MainWindow? _window;
    private Mutex? _instanceMutex;
    private EventWaitHandle? _activationEvent;
    private RegisteredWaitHandle? _activationWait;
    private EventWaitHandle? _assistanceActivationEvent;
    private RegisteredWaitHandle? _assistanceActivationWait;
    private bool _ownsInstanceMutex;
    private bool _changingService;

    internal bool IsExiting { get; private set; }
    public ControlApiClient? ControlApi { get; private set; }
    internal void ShowSessionNotification(string title, string message)
    {
        if (!Dispatcher.CheckAccess()) { Dispatcher.BeginInvoke(new Action(() => ShowSessionNotification(title, message))); return; }
        if (_tray is not null && !IsExiting) _tray.ShowBalloonTip(5000, title, message, Forms.ToolTipIcon.Info);
    }

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        if (e.Args is ["--file-shortcut", var jobId])
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(7));
            try { Shutdown(await FileShortcutAgent.ExecuteAsync(new RuntimeClient(), jobId, timeout.Token)); }
            catch (OperationCanceledException) { Shutdown(1); }
            return;
        }
        if (e.Args is ["--session-notice"])
        {
            try { new SessionNoticeWindow().Show(); }
            catch { Shutdown(1); }
            return;
        }
        // This mode must precede the single-instance activation path. A quiet
        // install or an exited tray UI must not disable clipboard synchronization.
        if (e.Args.Length > 0 && e.Args[0] == "--clipboard-job")
        {
            try
            {
                using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(7));
                var result = e.Args.Length == 2
                    ? await new ClipboardAgent(new RuntimeClient()).ExecuteAsync(e.Args[1], DesktopClipboard.Read, DesktopClipboard.Write, deadline.Token)
                    : 1;
                Shutdown(result);
            }
            catch { Shutdown(1); } // No modal window, clipboard payload, or error dump from a helper.
            return;
        }
        try
        {
            // Create the event first so an early second launch cannot lose its activation request.
            var user = WindowsIdentity.GetCurrent().User?.Value ?? Environment.UserName;
            var instanceKey = $@"Local\StreamHub.Host.{user}.{Process.GetCurrentProcess().SessionId}";
            _activationEvent = new EventWaitHandle(false, EventResetMode.AutoReset, instanceKey + ".Activate");
            _assistanceActivationEvent = new EventWaitHandle(false, EventResetMode.AutoReset, instanceKey + ".Assistance");
            _instanceMutex = new Mutex(false, instanceKey + ".Instance");
            try { _ownsInstanceMutex = _instanceMutex.WaitOne(0); }
            catch (AbandonedMutexException) { _ownsInstanceMutex = true; }

            if (!_ownsInstanceMutex)
            {
                AllowExistingInstanceToActivate();
                (e.Args.Contains("--assistance", StringComparer.OrdinalIgnoreCase) ? _assistanceActivationEvent : _activationEvent).Set();
                Shutdown();
                return;
            }

            try { AssistanceClient.CleanupPreviousSessions(); }
            catch (Exception error) when (error is System.IO.IOException or UnauthorizedAccessException)
            { System.Windows.MessageBox.Show("上次临时协助的本机文件尚未清理。新协助开始前会再次检查。", "InPalm"); }
            ControlApi = new ControlApiClient(new RuntimeClient());
            bool background = e.Args.Contains("--background", StringComparer.OrdinalIgnoreCase);
            if (!background && TrayService.IsStopped() &&
                System.Windows.MessageBox.Show("后台服务已停止。现在启动 InPalm 后台以接受连接？", "InPalm",
                    MessageBoxButton.YesNo, MessageBoxImage.Question) == MessageBoxResult.Yes)
                await ChangeServiceAsync(start: true);
            try { await ControlApi.StartAsync(); }
            catch (InvalidOperationException) { /* The desktop remains usable; the binding panel displays LastError. */ }
            _window = new MainWindow();
            _tray = new Forms.NotifyIcon
            {
                Text = "InPalm",
                Icon = LoadProductIcon(),
                Visible = true
            };
            var menu = new TrayMenu();
            menu.Items.Add("打开InPalm", null, (_, _) => ShowWindow());
            menu.Items.Add("刷新状态", null, (_, _) => _window.RefreshStatusFromTray());
            var start = menu.Items.Add("启动后台服务…", null, async (_, _) => await ChangeServiceAsync(start: true));
            var connection = menu.Items.Add("当前没有远程连接");
            connection.Enabled = false;
            var disconnect = menu.Items.Add("断开当前连接", null, (_, _) => _window.DisconnectSessionFromTray());
            disconnect.Enabled = false;
            menu.Opening += async (_, args) =>
            {
                if (_changingService || IsExiting) { args.Cancel = true; return; }
                start.Visible = TrayService.IsStopped();
                connection.Text = "正在读取连接状态…";
                disconnect.Enabled = false;
                var response = await new RuntimeClient().GetStatusAsync();
                if (IsExiting || menu.IsDisposed || _changingService) return;
                var status = response.Status;
                bool connected = response.Success && status is not null && (status.Remote.Streaming || status.Tablet.Streaming || status.Assistance?.State == "active");
                connection.Text = connected ? "正在连接：" + (status!.Assistance?.State == "active" ? status.Assistance.Name : status.Controller?.Name ?? "设备身份待核对") :
                    response.Success ? "当前没有远程连接" : "暂时无法读取连接状态";
                disconnect.Enabled = connected;
                if (_tray is not null) _tray.Text = connected ? "InPalm · 正在被远程控制" : "InPalm";
            };
            menu.Items.Add(new Forms.ToolStripSeparator());
            menu.Items.Add("立即恢复本机屏幕", null, (_, _) => _window.RecoverPrivacyScreenFromTray());
            menu.Items.Add("停止所有远程服务…", null, (_, _) => _window.StopServicesFromTray());
            menu.Items.Add(new Forms.ToolStripSeparator());
            menu.Items.Add("退出界面（服务继续运行）", null, (_, _) => ShutdownFromTray());
            menu.Items.Add("完全退出…", null, async (_, _) => await ChangeServiceAsync(start: false));
            _tray.ContextMenuStrip = menu;
            _tray.DoubleClick += (_, _) => ShowWindow();
            _activationWait = ThreadPool.RegisterWaitForSingleObject(_activationEvent, (_, _) =>
            {
                if (!Dispatcher.HasShutdownStarted)
                    Dispatcher.BeginInvoke(new Action(ShowWindow));
            }, null, Timeout.Infinite, executeOnlyOnce: false);
            _assistanceActivationWait = ThreadPool.RegisterWaitForSingleObject(_assistanceActivationEvent, (_, _) =>
            {
                if (!Dispatcher.HasShutdownStarted)
                    Dispatcher.BeginInvoke(new Action(() => { _window.OpenAssistance(); ShowWindow(); }));
            }, null, Timeout.Infinite, executeOnlyOnce: false);

            // Only an explicit background launch should start without a visible window.
            if (e.Args.Contains("--assistance", StringComparer.OrdinalIgnoreCase)) _window.OpenAssistance();
            if (!background) ShowWindow();
        }
        catch (Exception ex)
        {
            System.Windows.MessageBox.Show($"InPalm启动失败：{ex.Message}", "InPalm",
                MessageBoxButton.OK, MessageBoxImage.Error);
            IsExiting = true;
            Shutdown(1);
        }
    }

    private void ShowWindow()
    {
        if (_window is null || IsExiting) return;
        _window.Show();
        if (_window.WindowState == WindowState.Minimized) _window.WindowState = WindowState.Normal;
        _window.Activate();
        _window.RefreshStatusFromTray();
    }

    private static void AllowExistingInstanceToActivate()
    {
        using var current = Process.GetCurrentProcess();
        foreach (var process in Process.GetProcessesByName(current.ProcessName))
        {
            using (process)
            {
                try
                {
                    if (process.Id != current.Id && process.SessionId == current.SessionId)
                        AllowSetForegroundWindow((uint)process.Id);
                }
                catch (InvalidOperationException) { /* A concurrent launch may already have exited. */ }
            }
        }
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AllowSetForegroundWindow(uint processId);

    private void ShutdownFromTray()
    {
        IsExiting = true;
        Shutdown();
    }

    private async Task ChangeServiceAsync(bool start)
    {
        if (_changingService || IsExiting) return;
        if (_window?.ServiceChangeBlocked == true)
        {
            System.Windows.MessageBox.Show("正在处理其他操作，请稍后重试。", "InPalm");
            return;
        }
        if (!start && System.Windows.MessageBox.Show(
            "将中断当前连接和传输，停止 InPalm 后台、串流和内置组网。\n绑定和设置保留，重启 Windows 后服务仍会自启。是否完全退出？",
            "完全退出 InPalm", MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes) return;
        _changingService = true;
        if (_window is not null) _window.IsEnabled = false;
        try
        {
            string? error = await Task.Run(() => TrayService.Change(start));
            if (error is not null)
                System.Windows.MessageBox.Show(error, start ? "后台启动未完成" : "未完全退出",
                    MessageBoxButton.OK, MessageBoxImage.Warning);
            else if (!start) ShutdownFromTray();
        }
        finally
        {
            _changingService = false;
            if (!IsExiting && _window is not null)
            {
                _window.IsEnabled = true;
                _window.RefreshStatusFromTray();
            }
        }
    }

    private static Drawing.Icon LoadProductIcon()
    {
        try { return Drawing.Icon.ExtractAssociatedIcon(Environment.ProcessPath!) ?? Drawing.SystemIcons.Application; }
        catch { return Drawing.SystemIcons.Application; }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        IsExiting = true;
        _window?.DisposeWindow();
        _activationWait?.Unregister(null);
        _assistanceActivationWait?.Unregister(null);
        if (_tray is not null) { _tray.Visible = false; _tray.ContextMenuStrip?.Dispose(); _tray.Dispose(); }
        _activationEvent?.Dispose();
        _assistanceActivationEvent?.Dispose();
        if (_ownsInstanceMutex) _instanceMutex?.ReleaseMutex();
        _instanceMutex?.Dispose();
        base.OnExit(e);
    }
}
