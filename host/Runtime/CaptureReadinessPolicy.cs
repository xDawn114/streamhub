namespace StreamHub.Host.Runtime;

internal sealed record CaptureReadinessResult(long ElapsedMs, long? FirstServerInfo200Ms, int Polls);

/// <summary>Wait through unavailable status samples within one fixed capture startup budget.</summary>
internal sealed class CaptureReadinessPolicy(TimeProvider? timeProvider = null)
{
    internal static readonly TimeSpan MaximumWait = TimeSpan.FromSeconds(90);
    internal static readonly TimeSpan PollInterval = TimeSpan.FromMilliseconds(250);
    internal static readonly TimeSpan StartupWindow = TimeSpan.FromSeconds(3);
    internal static TimeSpan NextPoll(EngineStatus? engine, TimeSpan elapsed) =>
        engine is { Running: true, Desired: true, BackendBusy: false } && elapsed < StartupWindow
            ? TimeSpan.FromMilliseconds(100) : PollInterval;

    private readonly TimeProvider _time = timeProvider ?? TimeProvider.System;

    public async Task<CaptureReadinessResult> WaitAsync(string profile, Func<CancellationToken, Task<RuntimeResponse>> readStatus,
        CancellationToken cancellationToken, CaptureTiming? preparation = null)
    {
        if (profile is not ("remote" or "tablet")) throw new ArgumentException("Unknown capture profile.", nameof(profile));
        // Bound the status request itself as well as polling. A relative deadline
        // checked only after each request can overrun or reset during warmup.
        using var deadline = new CancellationTokenSource(MaximumWait, _time);
        using var pending = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, deadline.Token);
        var token = pending.Token;
        var started = _time.GetTimestamp();
        // The preparation snapshot precedes polling. Include it in both measurements, not in the polling budget.
        if (preparation is not null && (preparation.StartedTimestamp < 0 || preparation.StartedTimestamp > started))
            preparation = null;
        var origin = preparation?.StartedTimestamp ?? started;
        long? first200Ms = null;
        void Observe(CaptureTiming? sample, long received)
        {
            if (first200Ms is null && preparation is not null && sample?.StartedTimestamp == origin &&
                sample.FirstServerInfo200Timestamp is long timestamp && timestamp >= origin && timestamp <= received)
                first200Ms = (long)_time.GetElapsedTime(origin, timestamp).TotalMilliseconds;
        }
        Observe(preparation, started);
        var polls = 0;
        try
        {
            while (true)
            {
                token.ThrowIfCancellationRequested();
                // RuntimeClient reports its own five-second IPC timeout and
                // unavailable service as a failed response. During capture these
                // are missing samples, not proof that initialization has failed.
                polls++;
                var response = await readStatus(token).WaitAsync(token).ConfigureAwait(false);
                token.ThrowIfCancellationRequested();
                if (profile == "tablet" && response.Success && response.Status?.Tablet is { TabletCaptureUnavailable: true } failed)
                    throw new InvalidOperationException(failed.Message);
                var engine = response.Success && response.Status is { } status
                    ? (profile == "tablet" ? status.Tablet : status.Remote) : null;
                var received = _time.GetTimestamp();
                Observe(engine?.CaptureTiming, received);
                if (engine is { Healthy: true })
                {
                    // A replacement preparation cannot complete the earlier window's timing pair.
                    if (engine.CaptureTiming is { } final && final.StartedTimestamp != origin)
                        return new CaptureReadinessResult((long)_time.GetElapsedTime(started, received).TotalMilliseconds, null, polls);
                    var elapsed = (long)_time.GetElapsedTime(origin, received).TotalMilliseconds;
                    return new CaptureReadinessResult(elapsed, first200Ms, polls);
                }
                await Task.Delay(NextPoll(engine, _time.GetElapsedTime(started, received)), _time, token).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) when (deadline.IsCancellationRequested && !cancellationToken.IsCancellationRequested)
        {
            throw new TimeoutException("Capture did not become healthy within the startup budget.");
        }
    }
}
