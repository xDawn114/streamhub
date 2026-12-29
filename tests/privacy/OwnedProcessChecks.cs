using System.Diagnostics;
using System.Runtime.InteropServices;
using StreamHub.Service;

internal static class OwnedProcessChecks
{
    public static async Task RunAsync()
    {
        var checks = 0;
        void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
            checks++;
        }

        var start = new ProcessStartInfo(Environment.ProcessPath!)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true
        };
        if (Path.GetFileNameWithoutExtension(start.FileName).Equals("dotnet", StringComparison.OrdinalIgnoreCase))
            start.ArgumentList.Add(typeof(OwnedProcessChecks).Assembly.Location);
        start.ArgumentList.Add("--owned-process-child");
        using var child = Process.Start(start) ?? throw new InvalidOperationException("Fixture process did not start.");
        using var observed = Process.GetProcessById(child.Id);
        using var owned = new OwnedProcess(observed, 0, IntPtr.Zero);
        using var kernelExit = new EventWaitHandle(false, EventResetMode.ManualReset);
        var current = GetCurrentProcess();
        if (!DuplicateHandle(current, kernelExit.SafeWaitHandle.DangerousGetHandle(), current,
            out var pendingHandle, 0, false, 2))
            throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
        // A waitable handle models kernel teardown independently of the managed
        // Process object's exit-code cache; this does not hang a real process.
        using var pending = new OwnedProcess(Process.GetProcessById(child.Id), 0, IntPtr.Zero, pendingHandle);
        try
        {
            Check(owned.Running, "Live process must be running.");
            Check(pending.Running, "Unsignaled native lifetime must be running.");
            await child.StandardInput.WriteLineAsync();
            await child.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(5));
            Check(child.ExitCode == -1, "Fixture must exit with the observed teardown exit code.");
            Check(!owned.Running, "Signaled process must be stopped.");
            Check(pending.Process.HasExited, "Managed process must already report exit.");
            Check(pending.Running && pending.Running,
                "Cached managed exit must not discard an unsignaled native lifetime.");
            kernelExit.Set();
            Check(!pending.Running, "Native exit signal must complete pending termination.");
            Check(owned.TryGetExitCode(out var code) && code == -1,
                "Exit-code diagnostics must preserve the native exit code.");
        }
        finally
        {
            if (!child.HasExited) { child.Kill(); await child.WaitForExitAsync(); }
        }
        Console.WriteLine($"OwnedProcess lifetime checks passed: {checks}.");
    }

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool DuplicateHandle(IntPtr sourceProcess, IntPtr sourceHandle,
        IntPtr targetProcess, out IntPtr targetHandle, uint access, bool inherit, uint options);
}
