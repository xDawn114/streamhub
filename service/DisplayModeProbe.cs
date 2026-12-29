using System.Buffers.Binary;
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;
using StreamHub.Host.Display;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed class TabletDisplayRejectedException(string message) : InvalidOperationException(message);

internal sealed class TabletDisplayProgress
{
    // The authenticated helper sends bounded numeric checkpoints before the existing 0/1 result header.
    private const int Checkpoint = 2;
    // Cold attachment with rotation uses 16 stages before reading the output and sending the result.
    private const int MaxCheckpoints = 18;
    internal const string ConfigurationIO = nameof(ConfigurationIO);
    internal const string ConfigurationAccessDenied = nameof(ConfigurationAccessDenied);
    private bool _writeAttempted;
    private TabletDisplayStage? _last;
    private TabletDisplayStage? _beforeRollback;
    private readonly StringBuilder _durations = new();
    private int _lastMs;
    public string Stage { get; private set; } = "Connect";
    public string Selected { get; private set; } = "none";

    public void Observe(TabletDisplayStage stage, TabletDisplayMode? mode, int elapsedMs)
    {
        // Markers precede the operation. A bad diagnostic clock must not change display negotiation.
        if (_lastMs < 0 || elapsedMs < _lastMs || elapsedMs > 15000) _lastMs = -1;
        else
        {
            _durations.Append(' ').Append(_last?.ToString() ?? "Start").Append('=').Append(elapsedMs - _lastMs);
            _lastMs = elapsedMs;
        }
        // A rotation test can follow a real activation in the same call.
        _writeAttempted |= stage is TabletDisplayStage.ApplyConfig or TabletDisplayStage.ApplyMode or TabletDisplayStage.Rollback;
        _beforeRollback = stage == TabletDisplayStage.Rollback ? _last : null;
        _last = stage;
        Stage = stage.ToString();
        if (mode is not null) Selected = $"{mode.Width}x{mode.Height}@{mode.RefreshRate}/{mode.Orientation}";
    }

    public void BeginExitWait() => Stage = "WaitForExit";

    public void ReportSuccess(Action<string> log)
    {
        if (_last == TabletDisplayStage.WriteResult && _lastMs >= 0)
            log($"[tablet-display-timing] selected={Selected} configMs={_lastMs}{_durations}");
    }

    public void Report(Action<string> log, string reason, string? stage = null)
    {
        var prior = _beforeRollback is null ? "" : $" beforeRollback={_beforeRollback}";
        log($"[tablet-display] stage={stage ?? Stage} selected={Selected} error={reason}{prior}");
    }

    public InvalidOperationException Failure(string message, Action<string> log)
    {
        if (message is ConfigurationIO or ConfigurationAccessDenied)
        {
            Report(log, message, _last?.ToString() ?? "Connected");
            return new InvalidOperationException(message == ConfigurationAccessDenied
                ? "电脑没有权限读取副屏配置，请检查虚拟显示器的访问权限。"
                : "电脑读写副屏配置失败，请检查虚拟显示器状态后重试。");
        }
        var retry = !_writeAttempted && _last is TabletDisplayStage.TestMode or TabletDisplayStage.ValidateConfig;
        var reason = retry ? "ConfigurationRejected" : "ConfigurationFailed";
        Report(log, reason, _last?.ToString());
        return retry ? new TabletDisplayRejectedException(message) : new InvalidOperationException(message);
    }

    public static void Write(Stream pipe, TabletDisplayStage stage, TabletDisplayMode? mode, int elapsedMs = 0)
    {
        var bytes = new byte[28];
        void Set(int offset, int value) => BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(offset, 4), value);
        Set(0, Checkpoint); Set(4, mode?.Width ?? 0); Set(8, mode?.Height ?? 0);
        // Offset 20 is unused in checkpoints; in the separate result header it remains the degraded flag.
        Set(12, mode?.RefreshRate ?? 0); Set(16, mode?.Orientation ?? 0); Set(20, elapsedMs); Set(24, (int)stage);
        try { pipe.Write(bytes); }
        catch (IOException) { /* A disconnected observer must not interrupt display rollback. */ }
        catch (InvalidOperationException) when (pipe is PipeStream { IsConnected: false }) { }
    }

    public async Task<byte[]> ReadHeaderAsync(Stream pipe, CancellationToken token)
    {
        Stage = "Connected";
        var bytes = new byte[28];
        int Read(int offset) => BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(offset, 4));
        for (var i = 0; i <= MaxCheckpoints; i++)
        {
            await pipe.ReadExactlyAsync(bytes, token).ConfigureAwait(false);
            if (Read(0) != Checkpoint) { Stage = "Result"; return bytes; }
            var stage = (TabletDisplayStage)Read(24);
            if (!Enum.IsDefined(stage)) throw new InvalidOperationException("副屏显示助手阶段无效。");
            TabletDisplayMode? mode = null;
            if (Read(4) != 0)
            {
                TabletModeSelection.Validate(new(Read(4), Read(8), Read(12), Read(16)));
                mode = new(Read(4), Read(8), Read(12), Read(16));
            }
            Observe(stage, mode, Read(20));
        }
        throw new InvalidOperationException("副屏显示助手阶段数量无效。");
    }
}

/// <summary>Reads the console desktop's primary display without trusting Session 0 display defaults.</summary>
internal static class DisplayModeProbe
{
    private const string Prefix = "StreamHub.DisplayMode.";
    private const string TabletPrefix = "StreamHub.TabletMode.";

    public static bool IsValidPipeName(string name) => name.StartsWith(Prefix, StringComparison.Ordinal) &&
        name.Length == Prefix.Length + 32 && Guid.TryParseExact(name[Prefix.Length..], "N", out _);
    public static bool IsValidTabletPipeName(string name) => name.StartsWith(TabletPrefix, StringComparison.Ordinal) &&
        name.Length == TabletPrefix.Length + 32 && Guid.TryParseExact(name[TabletPrefix.Length..], "N", out _);

    public static async Task<HostDisplayMode> ReadAsync(string root, bool interactive, CancellationToken cancellationToken)
    {
        if (interactive) return HostDisplayMode.ReadPrimary();
        var bytes = await ReadDisplayAsync(root, false, "--display-mode", 12, cancellationToken).ConfigureAwait(false);
        var mode = new HostDisplayMode(BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(0, 4)),
            BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(4, 4)), BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(8, 4)));
        if (mode.Width is < 320 or > 32768 || mode.Height is < 200 or > 32768 || mode.RefreshRate is < 1 or > 1000)
            throw new InvalidOperationException("电脑主屏返回的显示模式无效。");
        return mode;
    }

    public static async Task<Guid> ReadTabletOutputAsync(string root, bool interactive, CancellationToken token)
    {
        var bytes = await ReadDisplayAsync(root, interactive, "--tablet-output", 16, token).ConfigureAwait(false);
        var output = new Guid(bytes);
        return output != Guid.Empty ? output : throw new InvalidOperationException("未能确认副屏采集目标。");
    }

    private static async Task<byte[]> ReadDisplayAsync(string root, bool interactive, string operation, int length, CancellationToken cancellationToken)
    {
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到显示助手。");
        var pipeName = Prefix + Guid.NewGuid().ToString("N");
        // SessionLauncher retains the service's SYSTEM token when moving the
        // helper to winsta0\default, so CurrentUserOnly allows that helper only.
        using var pipe = new NamedPipeServerStream(pipeName, PipeDirection.In, 1,
            PipeTransmissionMode.Byte, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(10));
        using var helper = SessionLauncher.Start(executable,
            [operation, pipeName, Number(Environment.ProcessId)], root, interactive);
        try
        {
            await pipe.WaitForConnectionAsync(timeout.Token).ConfigureAwait(false);
            if (!GetNamedPipeClientProcessId(pipe.SafePipeHandle, out var clientId) || clientId != (uint)helper.Process.Id)
                throw new InvalidOperationException("显示助手身份校验失败。");
            var bytes = new byte[length];
            await pipe.ReadExactlyAsync(bytes, timeout.Token).ConfigureAwait(false);
            await helper.WaitForExitAsync(timeout.Token).ConfigureAwait(false);
            if (helper.ExitCode != 0 || (!interactive && helper.SessionId != SessionLauncher.ActiveSession))
                throw new InvalidOperationException("显示助手未完成读取或电脑登录会话已切换，请重新连接。");
            return bytes;
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        { throw new InvalidOperationException("读取电脑显示信息超时，请确认电脑已登录且实体屏已打开。"); }
        finally
        {
            StopHelper(helper);
        }
    }

    public static async Task WriteAsync(string pipeName, int serverId, bool tabletOutput)
    {
        if (!IsValidPipeName(pipeName) || serverId <= 0) throw new InvalidOperationException("显示助手参数无效。");
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        using var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.Out, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        await pipe.ConnectAsync(timeout.Token).ConfigureAwait(false);
        if (!GetNamedPipeServerProcessId(pipe.SafePipeHandle, out var actualServerId) || actualServerId != (uint)serverId)
            throw new InvalidOperationException("显示服务身份校验失败。");
        if (tabletOutput)
        {
            await pipe.WriteAsync(DisplayController.ReadTabletOutput().ToByteArray(), timeout.Token).ConfigureAwait(false);
            return;
        }
        var mode = HostDisplayMode.ReadPrimary();
        var bytes = new byte[12];
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(0, 4), mode.Width);
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(4, 4), mode.Height);
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(8, 4), mode.RefreshRate);
        await pipe.WriteAsync(bytes, timeout.Token).ConfigureAwait(false);
        await pipe.FlushAsync(timeout.Token).ConfigureAwait(false);
    }

    /// <summary>Negotiates and applies the tablet mode in the active console session, never Session 0.</summary>
    public static async Task<TabletDisplayNegotiation> ConfigureTabletAsync(string root, bool interactive,
        TabletDisplayRequest request, CancellationToken cancellationToken, Action<OwnedProcess> finishHelper, Action<string> log)
    {
        TabletModeSelection.Validate(request);
        if (interactive)
        {
            var progress = new TabletDisplayProgress();
            var clock = Stopwatch.StartNew();
            TabletDisplayNegotiation result;
            try { result = DisplayController.ConfigureDynamic(request,
                (stage, mode) => progress.Observe(stage, mode, (int)clock.ElapsedMilliseconds)); }
            catch (InvalidOperationException ex) { throw progress.Failure(ex.Message, log); }
            catch (IOException) { throw progress.Failure(TabletDisplayProgress.ConfigurationIO, log); }
            catch (UnauthorizedAccessException) { throw progress.Failure(TabletDisplayProgress.ConfigurationAccessDenied, log); }
            progress.Observe(TabletDisplayStage.WriteResult, result.Mode, (int)clock.ElapsedMilliseconds);
            progress.ReportSuccess(log);
            return result;
        }
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到副屏显示助手。");
        var pipeName = TabletPrefix + Guid.NewGuid().ToString("N");
        using var pipe = new NamedPipeServerStream(pipeName, PipeDirection.In, 1,
            PipeTransmissionMode.Byte, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(15));
        var helper = SessionLauncher.Start(executable,
            ["--tablet-display", pipeName, Number(Environment.ProcessId), Number(request.Width), Number(request.Height),
                Number(request.RefreshRate), Number(request.Orientation)], root, false);
        try { return await ReceiveTabletAsync(pipe, request, helper, timeout.Token, log).ConfigureAwait(false); }
        catch (OperationCanceledException ex) when (!cancellationToken.IsCancellationRequested)
        { throw new TimeoutException("副屏模式配置超时，请确认电脑已解锁且实体屏已打开。", ex); }
        finally { finishHelper(helper); }
    }

    internal static async Task<TabletDisplayNegotiation> ReceiveTabletAsync(NamedPipeServerStream pipe,
        TabletDisplayRequest request, OwnedProcess helper, CancellationToken token, Action<string> log)
    {
        var progress = new TabletDisplayProgress();
        try
        {
            await pipe.WaitForConnectionAsync(token).ConfigureAwait(false);
            if (!GetNamedPipeClientProcessId(pipe.SafePipeHandle, out var clientId) || clientId != (uint)helper.Process.Id)
                throw new InvalidOperationException("副屏显示助手身份校验失败。");
            var bytes = await progress.ReadHeaderAsync(pipe, token).ConfigureAwait(false);
            int Read(int offset) => BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(offset, 4));
            var errorLength = Read(24);
            if (errorLength is < 0 or > 2048 || Read(20) is not (0 or 1) || Read(0) is not (0 or 1))
                throw new InvalidOperationException("副屏显示助手返回的数据无效。");
            var errorBytes = new byte[errorLength];
            await pipe.ReadExactlyAsync(errorBytes, token).ConfigureAwait(false);
            var countBytes = new byte[4];
            await pipe.ReadExactlyAsync(countBytes, token).ConfigureAwait(false);
            var count = BinaryPrimitives.ReadInt32LittleEndian(countBytes);
            if (count is < 0 or > 128) throw new InvalidOperationException("副屏模式数量无效。");
            var success = Read(0) == 0;
            var modeBytes = new byte[count * 16 + (success ? 16 : 0)];
            await pipe.ReadExactlyAsync(modeBytes, token).ConfigureAwait(false);
            var modes = new TabletDisplayMode[count];
            for (var i = 0; i < count; i++)
            {
                var mode = ReadMode(modeBytes.AsSpan(i * 16, 16));
                if (!TabletModeSelection.IsStreamable(mode) || mode.Orientation != request.Orientation)
                    throw new InvalidOperationException("副屏支持模式的尺寸、刷新率或方向无效。");
                modes[i] = mode;
            }
            var output = success ? new Guid(modeBytes.AsSpan(count * 16)) : Guid.Empty;
            if (success && output == Guid.Empty) throw new InvalidOperationException("副屏显示助手未返回采集目标。");
            progress.BeginExitWait();
            await helper.WaitForExitAsync(token).ConfigureAwait(false);
            if (helper.SessionId != SessionLauncher.ActiveSession)
                throw new InvalidOperationException("电脑登录会话已切换，请重新连接副屏。");
            var exitCode = helper.ExitCode;
            if (Read(0) == 1 && exitCode == 1 && errorLength > 0 && count == 0 &&
                Read(4) == 0 && Read(8) == 0 && Read(12) == 0 && Read(16) == 0 && Read(20) == 0)
                throw progress.Failure(Encoding.UTF8.GetString(errorBytes), log);
            if (Read(0) != 0 || exitCode != 0 || errorLength != 0)
                throw new InvalidOperationException("副屏模式配置结果不一致，请重新连接。");
            var actual = new TabletDisplayMode(Read(4), Read(8), Read(12), Read(16), Read(20) != 0);
            if (!modes.Contains(actual with { Degraded = false }) || actual.Degraded !=
                (actual.Width != request.Width || actual.Height != request.Height || actual.RefreshRate != request.RefreshRate))
                throw new InvalidOperationException("副屏显示助手返回的协商结果不一致。");
            progress.ReportSuccess(log);
            return new(actual, modes, output);
        }
        catch (Exception ex) when (ex is OperationCanceledException or IOException)
        {
            progress.Report(log, ex.GetType().Name);
            if (ex is EndOfStreamException)
                throw new EndOfStreamException("电脑副屏配置助手的回复中断，请等待副屏回收后重新连接。", ex);
            throw;
        }
    }

    public static Task WriteTabletAsync(string pipeName, int serverId, TabletDisplayRequest request) =>
        WriteTabletAsync(pipeName, serverId, request, DisplayController.ConfigureDynamic);

    internal static async Task WriteTabletAsync(string pipeName, int serverId, TabletDisplayRequest request,
        Func<TabletDisplayRequest, Action<TabletDisplayStage, TabletDisplayMode?>, TabletDisplayNegotiation> configure)
    {
        if (!IsValidTabletPipeName(pipeName) || serverId <= 0) throw new InvalidOperationException("副屏显示助手参数无效。");
        TabletDisplayNegotiation? result = null;
        TabletModeSelection.Validate(request);
        using var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.Out, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        await pipe.ConnectAsync(13_000).ConfigureAwait(false);
        if (!GetNamedPipeServerProcessId(pipe.SafePipeHandle, out var actualServerId) || actualServerId != (uint)serverId)
            throw new InvalidOperationException("副屏显示服务身份校验失败。");
        string? error = null;
        var clock = Stopwatch.StartNew();
        void Mark(TabletDisplayStage stage, TabletDisplayMode? mode) =>
            TabletDisplayProgress.Write(pipe, stage, mode, (int)clock.ElapsedMilliseconds);
        try { result = configure(request, Mark); }
        catch (Exception ex) when (ex is InvalidOperationException or ArgumentException or OverflowException)
        { error = ex.Message; }
        // File and registry exceptions can include private paths. Only send the category.
        catch (IOException) { error = TabletDisplayProgress.ConfigurationIO; }
        catch (UnauthorizedAccessException) { error = TabletDisplayProgress.ConfigurationAccessDenied; }
        if (result is not null) Mark(TabletDisplayStage.WriteResult, result.Mode);
        var errorBytes = Encoding.UTF8.GetBytes((error ?? "")[..Math.Min(error?.Length ?? 0, 512)]);
        var actual = result?.Mode;
        var modes = result?.SupportedModes ?? [];
        var bytes = new byte[28];
        void Write(int offset, int value) => BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(offset, 4), value);
        Write(0, error is null ? 0 : 1); Write(4, actual?.Width ?? 0); Write(8, actual?.Height ?? 0);
        Write(12, actual?.RefreshRate ?? 0); Write(16, actual?.Orientation ?? 0); Write(20, actual?.Degraded == true ? 1 : 0);
        Write(24, errorBytes.Length);
        // The server owns the 15 s deadline. A slow synchronous display call must not cancel its own reply.
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        await pipe.WriteAsync(bytes, timeout.Token).ConfigureAwait(false);
        await pipe.WriteAsync(errorBytes, timeout.Token).ConfigureAwait(false);
        var modeBytes = new byte[4 + modes.Length * 16 + (result is null ? 0 : 16)];
        BinaryPrimitives.WriteInt32LittleEndian(modeBytes.AsSpan(0, 4), modes.Length);
        for (var i = 0; i < modes.Length; i++)
            WriteMode(modeBytes.AsSpan(4 + i * 16, 16), modes[i]);
        result?.Output.TryWriteBytes(modeBytes.AsSpan(4 + modes.Length * 16));
        await pipe.WriteAsync(modeBytes, timeout.Token).ConfigureAwait(false);
        await pipe.FlushAsync(timeout.Token).ConfigureAwait(false);
        if (error is not null) Environment.ExitCode = 1;
    }

    private static TabletDisplayMode ReadMode(ReadOnlySpan<byte> bytes) => new(
        BinaryPrimitives.ReadInt32LittleEndian(bytes), BinaryPrimitives.ReadInt32LittleEndian(bytes[4..]),
        BinaryPrimitives.ReadInt32LittleEndian(bytes[8..]), BinaryPrimitives.ReadInt32LittleEndian(bytes[12..]));

    private static void WriteMode(Span<byte> bytes, TabletDisplayMode mode)
    {
        BinaryPrimitives.WriteInt32LittleEndian(bytes, mode.Width);
        BinaryPrimitives.WriteInt32LittleEndian(bytes[4..], mode.Height);
        BinaryPrimitives.WriteInt32LittleEndian(bytes[8..], mode.RefreshRate);
        BinaryPrimitives.WriteInt32LittleEndian(bytes[12..], mode.Orientation);
    }

    internal sealed class TabletVerifier(string root, bool interactive)
    {
        private sealed record Worker(Guid Output, NamedPipeServerStream Pipe, OwnedProcess Process) : IDisposable
        {
            public bool Authenticated { get; set; }

            public void Dispose()
            {
                Pipe.Dispose();
                StopHelper(Process);
                Process.Dispose();
            }
        }

        private readonly object _sync = new();
        private Worker? _idle;
        private long _generation;

        public void Reset()
        {
            Worker? old;
            lock (_sync)
            {
                _generation++;
                old = _idle;
                _idle = null;
            }
            old?.Dispose();
        }

        private Worker Start(Guid output)
        {
            var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到副屏显示助手。");
            var name = TabletPrefix + Guid.NewGuid().ToString("N");
            var pipe = new NamedPipeServerStream(name, PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
                PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
            try
            {
                var process = SessionLauncher.Start(executable,
                    ["--tablet-verify", name, Number(Environment.ProcessId), output.ToString("N")], root, interactive);
                return new(output, pipe, process);
            }
            catch { pipe.Dispose(); throw; }
        }

        // Overlap process startup only. No mode goes on the pipe before the normal authenticated check.
        public void Prestart(Guid output)
        {
            lock (_sync)
            {
                if (_idle is not null) return;
                try { _idle = Start(output); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or
                    InvalidOperationException or System.ComponentModel.Win32Exception)
                { return; } // A failed speculative launch leaves verification on its normal cold path.
                _generation++;
            }
        }

        // Borrow the helper, never its previous result. An overlapping prepare owns a new generation.
        public async Task<bool> VerifyAsync(TabletDisplayNegotiation display, CancellationToken token)
        {
            token.ThrowIfCancellationRequested();
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(TimeSpan.FromSeconds(3));
            var ct = deadline.Token;
            Worker? worker;
            long generation;
            lock (_sync)
            {
                generation = ++_generation;
                worker = _idle;
                _idle = null;
            }
            try
            {
                if (worker is not null && (worker.Output != display.Output ||
                    !worker.Process.Running || (!interactive && worker.Process.SessionId != SessionLauncher.ActiveSession)))
                {
                    worker.Dispose();
                    worker = null;
                }
                worker ??= Start(display.Output);
                if (!worker.Authenticated)
                {
                    await worker.Pipe.WaitForConnectionAsync(ct).ConfigureAwait(false);
                    if (!GetNamedPipeClientProcessId(worker.Pipe.SafePipeHandle, out var client) ||
                        client != (uint)worker.Process.Process.Id) return false;
                    worker.Authenticated = true;
                }
                // A rotation changes the requested mode, never the helper's bound output.
                var request = new byte[16];
                WriteMode(request, display.Mode);
                var response = new byte[1];
                await worker.Pipe.WriteAsync(request, ct).ConfigureAwait(false);
                await worker.Pipe.ReadExactlyAsync(response, ct).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();
                if (response[0] != 1 || !worker.Process.Running ||
                    (!interactive && worker.Process.SessionId != SessionLauncher.ActiveSession)) return false;
                lock (_sync)
                {
                    if (_generation != generation) return false;
                    _idle = worker;
                    worker = null;
                    return true;
                }
            }
            catch (OperationCanceledException) when (!token.IsCancellationRequested) { return false; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return false; }
            finally { worker?.Dispose(); }
        }
    }

    internal static async Task ServeVerifierAsync(string pipeName, int serverId, Func<TabletDisplayMode, bool> verify)
    {
        if (!IsValidTabletPipeName(pipeName) || serverId <= 0) throw new InvalidOperationException("副屏复核参数无效。");
        using var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.InOut, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        await pipe.ConnectAsync(3000).ConfigureAwait(false);
        if (!GetNamedPipeServerProcessId(pipe.SafePipeHandle, out var server) || server != (uint)serverId)
            throw new InvalidOperationException("显示服务身份校验失败。");
        var request = new byte[16];
        var response = new byte[1];
        while (await pipe.ReadAtLeastAsync(request, request.Length, throwOnEndOfStream: false).ConfigureAwait(false) == request.Length)
        {
            var mode = ReadMode(request);
            TabletModeSelection.Validate(new(mode.Width, mode.Height, mode.RefreshRate, mode.Orientation));
            response[0] = verify(mode) ? (byte)1 : (byte)0;
            await pipe.WriteAsync(response).ConfigureAwait(false);
            if (response[0] == 0) return;
        }
    }

    private static string Number(int value) => value.ToString(System.Globalization.CultureInfo.InvariantCulture);
    internal static void StopHelper(OwnedProcess helper)
    {
        try { if (helper.Running) helper.Process.Kill(entireProcessTree: true); }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { }
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint processId);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetNamedPipeServerProcessId(SafePipeHandle pipe, out uint processId);
}
