using System.Diagnostics;
using System.Security.Cryptography;
using StreamHub.Host.Runtime;

internal static class DownloadPacingChecks
{
    // Run as Program.cs in an isolated copy of tests/files/SharedFilesChecks.csproj.
    public static async Task<int> Main()
    {
        try
        {
            await RunAsync(Path.Combine(AppContext.BaseDirectory, "pacing-" + Guid.NewGuid().ToString("N")));
            return 0;
        }
        catch (InvalidOperationException error)
        {
            Console.Error.WriteLine("FAIL " + error.Message);
            return 1;
        }
    }

    private static async Task RunAsync(string root)
    {
        if (Directory.Exists(root)) throw new IOException("Use a fresh pacing fixture.");
        Directory.CreateDirectory(root);
        const string client = "pacing-fixture";
        const int block = FileTransferVault.ChunkBytes, rounds = 7;
        var key = new string('a', 64);
        bool streaming = false, allowed = true;
        var vault = new FileTransferVault(Path.Combine(root, "spool"), () => Volatile.Read(ref streaming))
        {
            DeviceFilePermission = id => id == client && Volatile.Read(ref allowed)
        };
        vault.Configure(true, root);
        vault.Register(client, "fixture", key);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(20));
        var bytes = new byte[block * rounds * 4 + 137];
        new Random(74).NextBytes(bytes);
        var task = vault.QueueOutgoing(client, "pacing.bin", bytes.Length);
        using (var input = new MemoryStream(bytes))
            await vault.StageOutgoingAsync(task.Id, input, deadline.Token);
        var digest = Convert.ToHexString(SHA256.HashData(bytes));
        TransferItem Progress() => vault.Get(task.Id, client, key);
        Check(Progress() is { State: "ready", Offset: 0 } && Progress().Sha256 == digest, "ready snapshot and digest");

        Task<byte[]> Read(long offset, CancellationToken token) => vault.ReadChunkAsync(task.Id, client, key, offset, token);
        Volatile.Write(ref streaming, true);
        using (var stop = CancellationTokenSource.CreateLinkedTokenSource(deadline.Token))
        {
            var cancelled = Read(0, stop.Token);
            Check(!cancelled.IsCompleted, "streaming delay pending before cancellation");
            stop.Cancel();
            try { await cancelled; throw new Exception("Cancelled chunk returned"); }
            catch (OperationCanceledException) when (stop.IsCancellationRequested && !deadline.IsCancellationRequested) { }
            Check(Progress().Offset == 0, "cancelled wait leaves offset unchanged");
        }

        var pending = Read(0, deadline.Token);
        var queued = Read(0, deadline.Token);
        Check(!pending.IsCompleted && !queued.IsCompleted, "two reads pending before scope removal");
        Volatile.Write(ref allowed, false);
        foreach (var request in new[] { pending, queued })
        {
            try { await request; throw new Exception("Revoked chunk returned"); }
            catch (TransferError e) when (e.Status == 403) { }
        }
        Volatile.Write(ref allowed, true);
        Check(Progress().Offset == 0, "revoked in-flight and queued reads return 403 and preserve offset");

        using var received = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        int offset = 0;
        var idle = new double[rounds]; var takeover = new double[rounds];
        var active = new double[rounds]; var recovery = new double[rounds];
        async Task<double> Measure(bool initial, bool startWhileWaiting = false)
        {
            Volatile.Write(ref streaming, initial);
            var start = Stopwatch.GetTimestamp();
            var chunk = Read(offset, deadline.Token);
            if (startWhileWaiting)
            {
                // With no queued I/O the first incomplete await is the idle pacing delay.
                if (chunk.IsCompleted) throw new Exception("No pending idle chunk to preempt");
                Volatile.Write(ref streaming, true);
            }
            var data = await chunk;
            var elapsed = Stopwatch.GetElapsedTime(start).TotalMilliseconds;
            if (data.Length != block || !data.AsSpan().SequenceEqual(bytes.AsSpan(offset, block)))
                throw new Exception("Wrong chunk at offset " + offset);
            received.AppendData(data);
            offset += block;
            if (Progress().Offset != offset) throw new Exception("Offset changed incorrectly");
            return elapsed;
        }
        Console.WriteLine("round,idle_ms,start_while_waiting_ms,streaming_ms,recovery_ms");
        for (int i = 0; i < rounds; i++)
        {
            idle[i] = await Measure(false);
            takeover[i] = await Measure(false, true);
            active[i] = await Measure(true);
            recovery[i] = await Measure(false);
            Console.WriteLine(FormattableString.Invariant($"{i+1},{idle[i]:F3},{takeover[i]:F3},{active[i]:F3},{recovery[i]:F3}"));
        }
        var last = await Read(offset, deadline.Token);
        received.AppendData(last);
        Check(last.Length == 137 && Progress().Offset == bytes.Length &&
            Convert.ToHexString(received.GetHashAndReset()) == digest, "same task resumes through tail with exact SHA256 " + digest);
        static double Median(double[] samples) => samples.Order().ElementAt(rounds / 2);
        var streamMs = 1000d * block / FileTransferVault.StreamingBytesPerSecond;
        var idleMs = 1000d * block / FileTransferVault.IdleBytesPerSecond;
        Console.WriteLine(FormattableString.Invariant($"median,{Median(idle):F3},{Median(takeover):F3},{Median(active):F3},{Median(recovery):F3}"));
        Check(streamMs == 62.5 && idleMs == 15.625, "256 KiB at 4 and 16 MiB/s");
        Check(Median(recovery) < streamMs && Median(idle) < streamMs, "next idle chunk leaves the streaming rate");
        Check(Median(active) >= streamMs, "steady playback uses the streaming budget");
        Check(takeover.Min() >= streamMs, "a stream starting during the idle wait preempts that same chunk");
    }

    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
        Console.WriteLine("PASS " + label);
    }
}
