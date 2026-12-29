using System.Text.Json;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private IHostLoginSecretStore? _hostLoginSecrets;
    internal Func<string?, bool, CancellationToken, Task<(DesktopInputState Desktop, LoginInputResult Login)>>? DesktopInputRequest { get; set; }
    internal Func<CancellationToken, Task>? LockDesktopRequest { get; set; }
    private bool _lockOnExitEnabled, _automaticLoginEnabled, _automaticLoginSubmit;
    private long _policyRevision;
    private string? _privacySuppressedLease;
    private string? _loginPreparationLease;
    private int _loginNotReadyAttempts;
    private DateTimeOffset _loginRetryAt;
    private string? _desktopStatusDiagnostic;
    private bool _desktopProbeHealthy;
    private (long Generation, bool Quiet, string Details) _lastAutoLoginKey;
    private DateTimeOffset _lastAutoLoginLogAt;

    private HostPolicySnapshot HostPolicy()
    {
        bool configured = _hostLoginSecrets?.Configured == true;
        bool automatic = _automaticLoginEnabled && configured;
        return new(_policyRevision, _privacyScreenEnabled, _lockOnExitEnabled, automatic,
            automatic && _automaticLoginSubmit, configured, _preventSleepMode, _hostLoginSecrets is not null);
    }

    // These commands have no HTTP routes. The runtime pipe authenticates the installer owner,
    // SYSTEM or a local administrator; HTTP receivers can only read HostPolicy().
    private async Task<RuntimeResponse> HandleHostPolicyAsync(RuntimeRequest request, CancellationToken token)
    {
        if (request.Command == "host-policy-status")
            return new(true, "电脑策略已读取。", PayloadJson: JsonSerializer.Serialize(HostPolicy(), RuntimeProtocol.JsonOptions));
        if (request.PolicyRevision != _policyRevision)
            return new(false, "电脑设置已更新，请重新读取后保存。", PayloadJson: JsonSerializer.Serialize(HostPolicy(), RuntimeProtocol.JsonOptions));
        if (request.Command == "host-policy-save")
        {
            bool privacy = request.PrivacyEnabled ?? _privacyScreenEnabled;
            var current = HostPolicy();
            bool automatic = request.AutomaticLoginEnabled ?? current.AutomaticLoginEnabled;
            if (automatic && !current.PasswordConfigured)
                return new(false, "请先在这台电脑保存 Windows 密码或 PIN。");
            if (request.LoginSubmit == true && (!automatic || !current.AutomaticLoginEnabled))
                return new(false, "请先单独开启自动填写，再开启自动确认登录。",
                    PayloadJson: JsonSerializer.Serialize(current, RuntimeProtocol.JsonOptions));
            var previous = (_privacyScreenEnabled, _lockOnExitEnabled, _automaticLoginEnabled, _automaticLoginSubmit);
            _privacyScreenEnabled = privacy;
            _lockOnExitEnabled = request.LockOnExit ?? _lockOnExitEnabled;
            _automaticLoginEnabled = automatic;
            _automaticLoginSubmit = automatic && (request.LoginSubmit ?? current.AutomaticLoginSubmit);
            try { await SaveDesiredAsync(token); }
            catch { (_privacyScreenEnabled, _lockOnExitEnabled, _automaticLoginEnabled, _automaticLoginSubmit) = previous; throw; }
            if (request.PrivacyEnabled is not null)
            {
                _privacyScreenFailures = 0; _privacyScreenRetryAt = default;
                _privacySuppressedLease = null;
            }
            await ReconcilePrivacyScreenAsync(token);
        }
        else if (request.Command == "host-policy-password-save")
        {
            if (_hostLoginSecrets is null) return new(false, "保存密码需要已安装的 Windows 后台服务。");
            _hostLoginSecrets.Save(request.LoginSecret ?? "");
            await SaveDesiredAsync(token);
        }
        else if (request.Command == "host-policy-password-clear")
        {
            var previous = (_automaticLoginEnabled, _automaticLoginSubmit);
            _automaticLoginEnabled = _automaticLoginSubmit = false;
            try { await SaveDesiredAsync(token); }
            catch { (_automaticLoginEnabled, _automaticLoginSubmit) = previous; throw; }
            _hostLoginSecrets?.Clear();
        }
        else return new(false, "无法识别此电脑设置操作。");
        return new(true, "电脑设置已保存。", PayloadJson: JsonSerializer.Serialize(HostPolicy(), RuntimeProtocol.JsonOptions));
    }

    private async Task<(DesktopInputState Desktop, LoginInputResult Login)> ReadHostDesktopAsync(
        string lease, string client, bool requestFill, CancellationToken token)
    {
        if (!_remoteSession.IsStreaming(lease, client, DateTimeOffset.UtcNow))
            throw new InvalidOperationException("当前远控会话已结束。");
        string? diagnostic = _desktopStatusDiagnostic;
        (DesktopInputState, LoginInputResult) Finish(LoginInputResult result, bool attempted = false, string? error = null)
        {
            LogAutoLogin(lease, result, diagnostic, attempted, error);
            return (_desktopInputState, result);
        }
        var login = new LoginInputResult("status");
        if (DateTimeOffset.UtcNow - _desktopInputReadAt > TimeSpan.FromMilliseconds(600))
        {
            diagnostic = null;
            try
            {
                var observed = await RequestDesktopInputAsync(null, false, token, value => diagnostic = value);
                _desktopInputState = observed.Desktop; _desktopInputReadAt = DateTimeOffset.UtcNow;
                _desktopStatusDiagnostic = diagnostic;
                _desktopProbeHealthy = observed.Login.State is "unlocked" or "status";
            }
            catch (Exception ex)
            {
                LogAutoLogin(lease, new("unavailable"), diagnostic, error: $" status-ex={DesktopInputProbe.ExceptionCode(ex)}");
                if (ex is OperationCanceledException) throw;
                // The desktop command forwards failures to the client; never forward a raw probe exception.
                throw new InvalidOperationException("无法读取电脑桌面输入状态，请稍后重试。");
            }
        }
        if (!_automaticLoginEnabled || _hostLoginSecrets?.Configured != true)
            return Finish(new(_hostLoginSecrets?.Configured == true ? "disabled-on-host" : "not-configured"));
        if (!_remoteSession.IsStreaming(lease, client, DateTimeOffset.UtcNow))
            throw new InvalidOperationException("当前远控会话已结束。");
        if (_loginPreparationLease != lease || _desktopInputState is { Known: true, Locked: false })
        {
            _loginPreparationLease = lease;
            _loginNotReadyAttempts = 0;
            _loginRetryAt = default;
        }
        if (!_desktopInputState.Known || !_desktopInputState.Locked)
            return Finish(new(requestFill ? "not-ready" : "status"));
        if (_loginInputUsed.Contains(lease)) return Finish(new("already-attempted"));
        if (DateTimeOffset.UtcNow < _loginRetryAt)
            return Finish(new("not-ready"));
        // Opening the Windows sign-in prompt is a user action, not a side effect of polling.
        if (!_desktopInputState.PasswordFocused) return Finish(new("not-ready"));
        if (_loginNotReadyAttempts >= 3) return Finish(new("not-ready"));
        if (!_loginInputUsed.Add(lease)) return Finish(new("already-attempted"));
        diagnostic = null;
        string? fillError = null;
        try
        {
            // Read only after the live lease and Windows password control were verified.
            // The existing helper rechecks owner SID, LogonUI, secure desktop and focus
            // before each input batch. Never send the password back to the receiver.
            var observed = await RequestDesktopInputAsync(_hostLoginSecrets.Read(), _automaticLoginSubmit, token, value => diagnostic = value);
            _desktopInputState = observed.Desktop; _desktopInputReadAt = DateTimeOffset.UtcNow;
            login = observed.Login;
            if (login.State == "not-ready")
            {
                // This result means the helper sent no keys. Partial or uncertain input is never retried.
                _loginInputUsed.Remove(lease);
                _loginNotReadyAttempts++;
                _loginRetryAt = DateTimeOffset.UtcNow.AddMilliseconds(900);
            }
        }
        catch (OperationCanceledException ex) when (token.IsCancellationRequested)
        {
            LogAutoLogin(lease, new("unavailable"), diagnostic, attempted: true, error: $" fill-ex={DesktopInputProbe.ExceptionCode(ex)}");
            throw;
        }
        catch (Exception ex)
        {
            // Uncertain input stays consumed for this lease; no retry or secret logging.
            login = new("unavailable");
            fillError = $" fill-ex={DesktopInputProbe.ExceptionCode(ex)}";
        }
        return Finish(login, attempted: true, error: fillError);
    }

    private void LogAutoLogin(string lease, LoginInputResult login, string? diagnostic, bool attempted = false, string? error = null)
    {
        if (string.IsNullOrEmpty(_data) || !Directory.Exists(Path.Combine(_data, "logs"))) return;
        var prefix = FormattableString.Invariant($"[auto-login] auto={_automaticLoginEnabled} cfg={_hostLoginSecrets?.Configured == true} submit={_automaticLoginSubmit}") +
            $" locked={_desktopInputState.Locked} focused={_desktopInputState.PasswordFocused} state={login.State}" +
            $" notReady={_loginNotReadyAttempts} used={_loginInputUsed.Contains(lease)}{error} diag=";
        // Use the helper's stable fields as the key, not the measured time of a poll.
        int timing = diagnostic?.IndexOf(" elapsedMs=", StringComparison.Ordinal) ?? -1;
        // A failed probe can still know the desktop is unlocked. Keep its periodic diagnostics.
        bool quiet = _desktopProbeHealthy && login.State == "status" && error is null &&
            _desktopInputState is { Known: true, Locked: false, PasswordFocused: false };
        var key = (_remoteSession.Generation, quiet, prefix + (timing >= 0 ? diagnostic![..timing] : diagnostic ?? "-"));
        var now = DateTimeOffset.UtcNow;
        if (!attempted && key == _lastAutoLoginKey && (quiet || now - _lastAutoLoginLogAt <= TimeSpan.FromSeconds(5))) return;
        try { Log(prefix + (diagnostic ?? "-")); }
        catch (UnauthorizedAccessException) { return; }
        _lastAutoLoginKey = key;
        _lastAutoLoginLogAt = now;
    }

    private Task<(DesktopInputState Desktop, LoginInputResult Login)> RequestDesktopInputAsync(
        string? password, bool submit, CancellationToken token, Action<string> trace) => DesktopInputRequest is not null
        ? DesktopInputRequest(password, submit, token)
        : DesktopInputProbe.RequestAsync(_root, _interactive,
            _ownerSid?.Value ?? throw new InvalidOperationException("授权的 Windows 用户不可用。"), password, submit, token, trace);
}
