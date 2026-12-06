using System.Diagnostics;
using System.Text.Json;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private async Task<RuntimeResponse> HandleFilesAsync(RuntimeRequest request, CancellationToken cancellationToken)
    {
        // File I/O never holds the runtime gate used by heartbeats, stop and
        // display reclamation. This remains independent even with large files.
        try
        {
            if (_files is null) throw new IOException("文件队列无法读取，文件功能已停用；远控不受影响。");
            if (request.Command == "files-configure") _files.Configure(request.TransferEnabled == true, request.FilePath ?? "", request.BrowseEnabled);
            if(request.Command=="files-root-add") _files.AddBrowseRoot(request.FilePath??"",_ownerSid?.Value??"");
            if(request.Command=="files-root-remove") _files.RemoveBrowseRoot(request.BrowseRootId??"");
            if(request.Command=="files-permissions") _files.SetDevicePermissions(request.ClientId??"",request.UploadAllowed==true,request.DeleteAllowed==true);
            if (request.Command == "files-grant") _files.Grant(request.ClientId ?? "", request.TransferEnabled == true);
            if (request.Command == "files-remove") _files.RemoveDevice(request.ClientId ?? "");
            if (request.Command == "files-cancel") await _files.CancelAsync(request.RequestId ?? "", cancellationToken);
            if (request.Command == "files-clear") await _files.ClearFinishedAsync(cancellationToken);
            return new(true, "文件传输状态已更新。", PayloadJson: JsonSerializer.Serialize(_files.Snapshot(), RuntimeProtocol.JsonOptions));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return new(false, "文件操作未完成：" + ex.Message); }
    }

    private static bool ClipboardAgentIdValid(string? id) => id is { Length: 32 } && id.All(char.IsAsciiHexDigit);

    private async Task<ClipboardPayload?> RequestClipboardAsync(string mode, string leaseId, string clientId,
        string action, ClipboardPayload? payload, CancellationToken token)
    {
        using var operation = _maintenance.Enter();
        return await _clipboard.RequestAsync(mode, leaseId, clientId, action, payload, token, RunClipboardAgentAsync);
    }

    private async Task RunClipboardAgentAsync(ClipboardJob job, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        var executable = Path.Combine(_root, "InPalm.exe");
        if (!File.Exists(executable)) throw new InvalidOperationException("电脑剪贴板组件缺失，请修复安装。");
        try
        {
            using var helper = SessionLauncher.Start(executable, ["--clipboard-job", job.Id], _root, _interactive,
                _ownerSid?.Value ?? throw new InvalidOperationException("授权的 Windows 用户不可用。"));
            // The job object bounds helper lifetime to this request and service.
            // Only the request ID is on the command line; content stays in the authenticated pipe.
            await helper.Process.WaitForExitAsync(token);
            if (helper.ExitCode != 0) throw new InvalidOperationException("电脑剪贴板暂时不可用，请解锁桌面后重试。");
        }
        catch (System.ComponentModel.Win32Exception)
        { throw new InvalidOperationException("无法访问已授权用户的剪贴板，请用安装时的 Windows 账号登录并解锁桌面。"); }
    }
}
