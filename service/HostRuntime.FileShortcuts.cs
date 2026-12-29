using System.ComponentModel;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime : IFileShortcuts
{
    private sealed class ShortcutCall(ShortcutOwner owner, string key, FileShortcutJob job, string id, OwnedProcess helper,
        FileTransferVault.ShortcutFile? upload)
    {
        public readonly ShortcutOwner Owner = owner;
        public readonly string Key = key;
        public readonly FileShortcutJob Job = job;
        public readonly string Id = id;
        public readonly OwnedProcess Helper = helper;
        public readonly FileTransferVault.ShortcutFile? Upload = upload;
        public bool Claimed;
        public bool Confirmed;
        public FileShortcutReport? Result;
        public bool GrantUnavailable;
        public bool PasteUnavailable => GrantUnavailable || (Job.Action == "paste" && Result is { Error: not null, PasteUnavailable: true });

        public TransferError Failure(int status, string message) => new(status, message)
        {
            PasteUnavailable = PasteUnavailable || (Confirmed && Upload?.FocusId is not null)
        };
    }

    private readonly object _shortcutGate = new();
    private ShortcutCall? _shortcut;
    private string? _lastPastedFocus;

    internal static void RequireRemoteControl(FileShortcutSession session, ControlDeviceRegistry devices,
        ControllerSession? controller, LiveSessionState live, DateTimeOffset now, ControlScope scope)
    {
        var principal = devices.Resolve(session.CredentialId);
        ControlDeviceRegistry.EnsureClient(principal, session.ClientId);
        ControlDeviceRegistry.EnsureScope(principal, ControlScope.Remote | ControlScope.Files | scope);
        if (principal.Legacy || controller is not { IndividuallyAuthenticated: true } || controller.CredentialId != principal.Id ||
            !live.IsStreaming(session.LeaseId, session.ClientId, now) || live.PrivacyHeartbeatExpired(now))
            throw new TransferError(403, "远控会话已变化，请重新连接后操作。");
    }

    private async Task<ShortcutOwner> VerifyShortcutAsync(FileShortcutSession session, string key, string action, CancellationToken token)
    {
        if (action == "selection")
        {
            if (_files!.BrowseRoots(session.ClientId, key).Length == 0)
                throw new TransferError(403, "请先在电脑上开启文件浏览并授权共享目录。");
        }
        else _files!.AuthorizeUpload(session.ClientId, key);
        await _gate.WaitAsync(token);
        try
        {
            var desktop = SessionLauncher.ActiveSession;
            if (_ownerSid is null || _controlDevices is null || _connectionsPaused || AssistanceReserved || _remoteBackendRelease.Pending ||
                _remote.Process is not { Running: true } engine || desktop == uint.MaxValue || engine.SessionId != desktop)
                throw new TransferError(403, "请先连接已授权用户的远控桌面。");
            RequireRemoteControl(session, _controlDevices, _remoteController, _remoteSession, DateTimeOffset.UtcNow,
                action is "selection" or "reveal" or "upload" ? ControlScope.None : ControlScope.Clipboard);
            return new(session, _remoteSession.Generation, _ownerSid.Value, desktop, engine.Process.Id, _controlDevices.Revision);
        }
        finally { _gate.Release(); }
    }

    public async Task<SelectedFile[]> SelectionAsync(FileShortcutSession session, string key, CancellationToken token)
    {
        var owner = await VerifyShortcutAsync(session, key, "selection", token);
        var result = await RunShortcutAsync(owner, key, new("selection", DateTimeOffset.UtcNow.AddSeconds(8)), token);
        var selected = _files!.ResolveSelection(session.ClientId, key, result.Paths ?? []);
        if (owner != await VerifyShortcutAsync(session, key, "selection", token))
            throw new TransferError(403, "远控会话已切换，请重新选择文件。");
        return selected;
    }

    public async Task<string> FocusAsync(FileShortcutSession session, string key, CancellationToken token)
    {
        var owner = await VerifyShortcutAsync(session, key, "focus", token);
        var result = await RunShortcutAsync(owner, key, new("focus", DateTimeOffset.UtcNow.AddSeconds(8)), token);
        if (result.Target is not { Length: 64 } target || owner != await VerifyShortcutAsync(session, key, "focus", token))
            throw new TransferError(409, "请在当前远控会话中点回原编辑框后重试。");
        return _files!.RememberFocus(owner, key, target, DateTimeOffset.UtcNow);
    }

    Task<ShortcutOwner> IFileShortcuts.UploadOwnerAsync(FileShortcutSession session, string key, bool forPaste, CancellationToken token) =>
        VerifyShortcutAsync(session, key, forPaste ? "paste" : "upload", token);

    public async Task LocateAsync(FileShortcutSession session, string key, string taskId, bool copyPath, CancellationToken token)
    {
        var action = copyPath ? "copy-path" : "reveal";
        var owner = await VerifyShortcutAsync(session, key, action, token);
        using var file = await _files!.OpenUploadAsync(owner, key, null, taskId, token);
        var job = new FileShortcutJob(action, DateTimeOffset.UtcNow.AddSeconds(8), PublishedPath: file.Path);
        await RunShortcutAsync(owner, key, job, token, file);
    }

    public async Task PasteAsync(FileShortcutSession session, string key, string focusId, string taskId, bool copyImage, CancellationToken token)
    {
        var action = copyImage ? "copy-image" : "paste";
        var owner = await VerifyShortcutAsync(session, key, action, token);
        using var file = await _files!.OpenUploadAsync(owner, key, focusId, taskId, token);
        var deadline = DateTimeOffset.UtcNow.AddSeconds(8);
        var job = new FileShortcutJob(action, deadline < file.ExpiresAt ? deadline : file.ExpiresAt, file.Target, file.Path);
        await RunShortcutAsync(owner, key, job, token, file);
    }

    private async Task<FileShortcutReport> RunShortcutAsync(ShortcutOwner owner, string key, FileShortcutJob job, CancellationToken token,
        FileTransferVault.ShortcutFile? upload = null)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(8));
        var id = Guid.NewGuid().ToString("N");
        ShortcutCall call;
        lock (_shortcutGate)
        {
            if (_shortcut is not null) throw new TransferError(409, "电脑正在处理文件快捷操作，请稍后重试。");
            token.ThrowIfCancellationRequested();
            // One selection shares a focus grant; keep consecutive absolute paths distinct.
            if (job.Action == "paste" && upload?.FocusId is { } focus && focus == _lastPastedFocus)
                job = job with { SeparatePath = true };
            try
            {
                var helper = SessionLauncher.Start(Path.Combine(_root, "InPalm.exe"), ["--file-shortcut", id], _root, _interactive, owner.Sid);
                _shortcut = call = new(owner, key, job, id, helper, upload);
            }
            catch (Win32Exception) { throw new TransferError(409, "请登录并解锁已授权用户的桌面后重试。"); }
        }
        using var process = call.Helper;
        bool timedOut = false;
        try { await process.WaitForExitAsync(timeout.Token); }
        catch (OperationCanceledException) when (!token.IsCancellationRequested) { timedOut = true; }
        // Retire under the confirmation lock before deciding if a timed-out write consumed the grant.
        finally { lock (_shortcutGate) _shortcut = null; }
        if (timedOut) throw call.Failure(504, "电脑桌面响应超时，请解锁后重试。");
        if (process.ExitCode != 0 || call.Result is null)
            throw call.Failure(409, "无法确认电脑桌面，请解锁并重新选择后重试。");
        if (call.Result.Error is { } message)
        {
            if (job.Action == "paste" && call.Result.CanCopyImage && !call.Confirmed && !call.PasteUnavailable)
                throw new ManualImageCopyRequired("原编辑框已变化或不支持定向粘贴。请点“复制图片到电脑”，再点回目标输入框手动粘贴。");
            throw call.Failure(409, message.Length is > 0 and <= 160 ? message : "请重新选择文件。");
        }
        if (upload is not null && !call.Confirmed) throw call.Failure(409, "文件操作授权已变化，请在当前远控会话中重试。");
        return call.Result;
    }

    // Only the exact normal-user child may claim this one-shot job; an administrator on the runtime pipe is not enough.
    private async Task<RuntimeResponse> HandleShortcutAgentAsync(NamedPipeServerStream pipe, RuntimeRequest request, CancellationToken token)
    {
        var denied = new RuntimeResponse(false, "文件快捷操作已过期或会话已变化。");
        ShortcutCall call;
        lock (_shortcutGate)
        {
            if (_shortcut is not { } pending || pending.Id != request.RequestId || pending.Result is not null ||
                !GetNamedPipeClientProcessId(pipe.SafePipeHandle, out var pid) || pending.Helper.Process.Id != pid ||
                !pending.Helper.Running || pending.Helper.SessionId != pending.Owner.Desktop) return denied;
            call = pending;
        }
        try
        {
            if (call.Owner != await VerifyShortcutAsync(call.Owner.Session, call.Key, call.Job.Action, token)) return denied;
            if (request.Command == "file-shortcut-claim" && call.Upload is { } file)
                _files!.VerifyUpload(call.Owner, call.Key, file, consume: false);
        }
        catch (TransferError error) when (error.PasteUnavailable)
        {
            lock (_shortcutGate) if (_shortcut == call) call.GrantUnavailable = true;
            return denied;
        }
        catch (Exception ex) when (ex is TransferError or UnauthorizedAccessException) { return denied; }
        lock (_shortcutGate)
        {
            if (_shortcut != call || call.Job.ExpiresAt <= DateTimeOffset.UtcNow || call.Result is not null) return denied;
            if (request.Command == "file-shortcut-claim" && !call.Claimed)
            {
                call.Claimed = true;
                return new(true, "", PayloadJson: JsonSerializer.Serialize(call.Job, RuntimeProtocol.JsonOptions));
            }
            if (request.Command == "file-shortcut-confirm" && call.Claimed && !call.Confirmed && call.Upload is { } upload)
            {
                try { _files!.VerifyUpload(call.Owner, call.Key, upload, consume: true); }
                catch (TransferError error) { call.GrantUnavailable |= error.PasteUnavailable; return denied; }
                call.Confirmed = true;
                return new(true, "");
            }
            if (request.Command != "file-shortcut-complete" || !call.Claimed || request.ShortcutReport is null) return denied;
            call.Result = request.ShortcutReport;
            if (call.Confirmed && call.Job.Action == "paste" && call.Result.Error is null)
                _lastPastedFocus = call.Upload?.FocusId;
            return new(true, "");
        }
    }

    [DllImport("kernel32.dll")] private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint pid);
}
