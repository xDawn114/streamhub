using System.Net;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private readonly RemoteBackendRelease _remoteBackendRelease;
    private sealed record RemoteVideo(long Generation, OwnedProcess Engine);
    private volatile RemoteVideo? _remoteVideo;
    private DateTimeOffset _nextRemoteReadback;

    // Under _gate. A BUSY app alone never authorizes a close: require a ready
    // heartbeat for this lease generation and this exact InPalm engine.
    private async Task ReapExpiredRemoteAsync(DateTimeOffset now, CancellationToken token)
    {
        var video = _remoteVideo;
        if (video is null || video.Generation != _remoteSession.Generation ||
            !ReferenceEquals(video.Engine, _remote.Process) || !video.Engine.Running ||
            _remoteSession.HasLease(now) || _remoteSession.LeaseIdentity is not { } owner ||
            _privacyScreen is not null || PrivacyDisplayBusy() || AssistanceReserved) return;
        if (_remoteBackendRelease.Pending && (now < _nextRemoteReadback ||
            !_remoteBackendRelease.CanFinishReadback(video.Engine, video.Generation))) return;

        try
        {
            await ReleaseRemoteBackendAsync(new("remote-release", "remote", LeaseId: owner.Lease,
                ClientId: owner.Client, ExitReason: "internal", EndBackend: true), false, token);
            Log("远控心跳超时，已确认原会话结束，可重新连接。");
        }
        catch (BackendReleaseException)
        {
            _nextRemoteReadback = now.AddSeconds(5);
            Log("远控心跳超时，尚未确认原会话结束，保留回收状态。");
        }
    }

    private void ResetRemoteSession()
    {
        if (_remoteBackendRelease is { } release && _remote.Process is { } engine)
            release.TrackEngineExit(_remoteSession, () => engine.Running);
        _remoteSession.Reset();
    }

    // Caller holds _gate through close, FREE readback and lease release. Never
    // grant a client permission to invoke Sunshine's global cancel afterwards.
    private async Task<BackendReleaseResult> ReleaseRemoteBackendAsync(RuntimeRequest request, bool shouldLock, CancellationToken token)
    {
        if (_remoteBackendRelease.ResolveReceipt(_remoteSession, request.LeaseId!, request.ClientId!) is { } receipt)
            return receipt;
        var engine = _remote.Process;
        if (engine is null || !engine.Running)
            return _remoteBackendRelease.CompleteExitedEngine(_remoteSession, request.LeaseId!, request.ClientId!, shouldLock);
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(TimeSpan.FromSeconds(4));
        try
        {
            return await _remoteBackendRelease.EndAsync(_remoteSession, request.LeaseId!, request.ClientId!, engine,
                () => engine.Running,
                (sent, completed, operation) => _backend.CloseAppAsync("remote", sent, completed, operation),
                ReadRemoteBackendFreeAsync, deadline.Token, shouldLock);
        }
        finally
        {
            if (_remoteBackendRelease.Pending)
            {
                // BeginBackendRelease suppresses ready evidence even on failure.
                // Reconcile independently of a cancelled caller, within one second.
                using var reconcile = new CancellationTokenSource(TimeSpan.FromSeconds(1));
                try { await ReconcilePrivacyScreenAsync(reconcile.Token); }
                catch (Exception) { Log("远控结束尚未确认，隐私状态将由监督任务继续核对。"); }
            }
        }
    }

    private async Task<bool> ReadRemoteBackendFreeAsync(CancellationToken token)
    {
        using var response = await _probe.GetAsync($"http://127.0.0.1:{ProfileStore.Port("remote")}/serverinfo", token);
        if (response.StatusCode != HttpStatusCode.OK) return false;
        return RemoteBackendRelease.IsFree(await response.Content.ReadAsStringAsync(token));
    }
}
