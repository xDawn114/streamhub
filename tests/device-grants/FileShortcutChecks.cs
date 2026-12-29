using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Security.Principal;
using System.Text.Json;
using Microsoft.AspNetCore.Http;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal sealed class FileShortcutChecks(FileTransferVault vault, ControlDeviceRegistry devices, ControllerSession controller) : IFileShortcuts
{
    private readonly LiveSessionState _live = new();
    private string[] _paths = [];
    private int _reads;
    private int _writes;
    private int _reveals;
    private int _copiedPaths;
    private string _sid = WindowsIdentity.GetCurrent().User!.Value;
    private FileShortcutReport? _pasteRejection;
    private int _writeFailure;
    private DateTimeOffset _now = DateTimeOffset.UtcNow;

    private ShortcutOwner Owner(FileShortcutSession session, ControlScope scope = ControlScope.Clipboard)
    {
        HostRuntime.RequireRemoteControl(session, devices, controller, _live, _now, scope);
        return new(session, _live.Generation, _sid, 1, 123, devices.Revision);
    }

    public Task<string> FocusAsync(FileShortcutSession session, string key, CancellationToken token) =>
        Task.FromResult(vault.RememberFocus(Owner(session), key, new string('F', 64), _now));

    Task<ShortcutOwner> IFileShortcuts.UploadOwnerAsync(FileShortcutSession session, string key, bool forPaste, CancellationToken token) =>
        Task.FromResult(Owner(session, forPaste ? ControlScope.Clipboard : ControlScope.None));

    public async Task LocateAsync(FileShortcutSession session, string key, string taskId, bool copyPath, CancellationToken token)
    {
        var owner = Owner(session, copyPath ? ControlScope.Clipboard : ControlScope.None);
        using var file = await vault.OpenUploadAsync(owner, key, null, taskId, token);
        if (file.Target is not null || file.FocusId is not null || file.Path != vault.Get(taskId, session.ClientId, key).PublishedPath)
            throw new Exception("location request must pin this task's published file without a paste target");
        vault.VerifyUpload(owner, key, file, consume: true);
        if (copyPath) _copiedPaths++; else _reveals++;
    }

    public async Task PasteAsync(FileShortcutSession session, string key, string focusId, string taskId, bool copyImage, CancellationToken token)
    {
        var owner = Owner(session);
        using var file = await vault.OpenUploadAsync(owner, key, focusId, taskId, token);
        if (!copyImage && _pasteRejection is { } report)
            throw PasteFailure(owner, key, file, report);
        vault.VerifyUpload(owner, key, file, consume: true);
        if (_writeFailure != 0) throw PasteFailure(owner, key, file, new(Error: "write unconfirmed"), _writeFailure);
        _writes++;
    }

    private static Exception PasteFailure(ShortcutOwner owner, string key, FileTransferVault.ShortcutFile file,
        FileShortcutReport report, int? confirmedStatus = null)
    {
        // Exercise the wire contract and service failure mapping without launching a desktop helper.
        var options = RuntimeProtocol.JsonOptions;
        var bytes = JsonSerializer.SerializeToUtf8Bytes(new RuntimeRequest("file-shortcut-complete", ShortcutReport: report), options);
        var result = JsonSerializer.Deserialize<RuntimeRequest>(bytes, options)!.ShortcutReport!;
        var job = new FileShortcutJob("paste", file.ExpiresAt, file.Target, file.Path);
        var type = typeof(HostRuntime).GetNestedType("ShortcutCall", BindingFlags.NonPublic)!;
        var call = Activator.CreateInstance(type, owner, key, job, "fixture", null, file)!;
        type.GetField("Result")!.SetValue(call, result);
        type.GetField("Confirmed")!.SetValue(call, confirmedStatus.HasValue);
        var failure = (TransferError)type.GetMethod("Failure")!.Invoke(call, [confirmedStatus ?? 409, result.Error])!;
        return result.CanCopyImage && !failure.PasteUnavailable ? new ManualImageCopyRequired(result.Error!) : failure;
    }

    public Task<SelectedFile[]> SelectionAsync(FileShortcutSession session, string key, CancellationToken token)
    {
        HostRuntime.RequireRemoteControl(session, devices, controller, _live, _now, ControlScope.None);
        _reads++;
        return Task.FromResult(vault.ResolveSelection(session.ClientId, key, _paths));
    }

    internal static async Task RunAsync(string root, RuntimeClient runtime, Action<bool, string> check)
    {
        const string clientId = "shortcut-client", leaseId = "shortcut-lease", selection = "/v1/files/selection";
        var key = new string('a', 64);
        var registry = new ControlDeviceRegistry();
        var grant = registry.Issue(clientId, "fixture");
        var legacy = RandomNumberGenerator.GetBytes(32);
        var shared = Directory.CreateDirectory(Path.Combine(root, "shared")).FullName;
        string folder = Directory.CreateDirectory(Path.Combine(shared, "中文 子目录")).FullName;
        string path = Path.Combine(folder, "one.txt");
        File.WriteAllBytes(path, [1, 2, 3]);
        string sibling = Directory.CreateDirectory(shared + "-private").FullName;
        File.WriteAllText(Path.Combine(sibling, "hidden.txt"), "private");
        var files = new FileTransferVault(Path.Combine(root, "queue"), throttle: false) { DeviceFilePermission = registry.FilePermission };
        files.Configure(true, shared, true);
        files.Register(clientId, "fixture", key);
        files.AddBrowseRoot(shared, WindowsIdentity.GetCurrent().User!.Value);
        string rootId = files.Snapshot().Settings.BrowseRoots!.Single().Id;
        var desktop = new FileShortcutChecks(files, registry, new(grant.Principal.Id, "fixture", "local", true)) { _paths = [path] };
        await using var api = new ControlApiServer(runtime, (_, _, _) => Task.CompletedTask, new([], legacy),
            X509KeyStorageFlags.EphemeralKeySet, files: files, deviceRegistry: registry, fileShortcuts: desktop);
        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
        typeof(ControlApiServer).GetField("_token", flags)!.SetValue(api, legacy);
        async Task<(int Status, JsonElement Body)> Send(string route, object body, string? fileKey = null, byte[]? bearer = null)
        {
            var context = new DefaultHttpContext();
            context.Connection.RemoteIpAddress = IPAddress.Loopback;
            context.Request.Method = "POST"; context.Request.Path = route;
            context.Request.Headers.Authorization = "Bearer " + Convert.ToHexString(bearer ?? grant.Token);
            context.Request.Headers["X-StreamHub-Client"] = clientId;
            context.Request.Headers["X-StreamHub-Key"] = fileKey ?? key;
            var bytes = body is string raw ? System.Text.Encoding.UTF8.GetBytes(raw) : JsonSerializer.SerializeToUtf8Bytes(body);
            context.Request.ContentType = "application/json"; context.Request.ContentLength = bytes.Length;
            context.Request.Body = new MemoryStream(bytes); context.Response.Body = new MemoryStream();
            await (Task)typeof(ControlApiServer).GetMethod("HandleAsync", flags)!.Invoke(api, [context])!;
            context.Response.Body.Position = 0;
            return (context.Response.StatusCode, await JsonSerializer.DeserializeAsync<JsonElement>(context.Response.Body));
        }
        var identity = new { mode = "remote", leaseId, clientId };
        desktop._live.Prepare(leaseId, clientId, desktop._now);
        check((await Send(selection, identity)).Status == 403, "prepared lease alone cannot read selection");
        desktop._live.Heartbeat(leaseId, clientId, true, desktop._now);
        check((await Send(selection, identity, "wrong")).Status == 403, "file key mandatory for shortcuts");
        check((await Send(selection, identity, bearer: legacy)).Status == 403, "legacy bearer cannot access shortcuts");
        check((await Send(selection, identity with { mode = "tablet" })).Status == 403, "tablet rejected");
        check((await Send(selection, identity with { clientId = "other-client" })).Status == 403, "body must match bound client");
        check((await Send(selection, identity with { leaseId = "other-lease" })).Status == 403, "wrong lease rejected");
        check((await Send(selection, new { identity.mode, clientId, leaseId, path })).Status == 400, "selection cannot supply a path");
        check((await Send(selection, "{\"mode\":\"remote\",\"Mode\":\"remote\"}")).Status == 400, "duplicate fields rejected");
        registry.SetScope(grant.Principal.Id, ControlScope.Files);
        check((await Send(selection, identity)).Status == 403 && desktop._reads == 0, "no desktop observation before all grants");
        registry.SetScope(grant.Principal.Id, ControlScope.Files | ControlScope.Remote);
        var result = await Send(selection, identity);
        var item = result.Body.GetProperty("files")[0];
        var version = item.GetProperty("selectionVersion").GetString()!;
        var relative = item.GetProperty("path").GetString()!;
        check(result.Status == 200 && result.Body.GetProperty("success").GetBoolean() && result.Body.EnumerateObject().Count() == 2 &&
            item.EnumerateObject().Count() == 5 && item.GetProperty("rootId").GetString() == rootId &&
            relative == "中文 子目录/one.txt" && item.GetProperty("name").GetString() == "one.txt" && item.GetProperty("size").GetInt64() == 3 &&
            version.Length == 64 && version.All(char.IsAsciiHexDigitUpper) && files.Snapshot().Items.Length == 0,
            "selection returns only fetch metadata and an uppercase SHA-256 version without staging");
        var secondPath = Path.Combine(shared, "two.txt");
        File.WriteAllText(secondPath, "test");
        desktop._paths = [secondPath, path];
        var selected = await Send(selection, identity);
        check(selected.Status == 200 && selected.Body.GetProperty("files").EnumerateArray().Select(x => x.GetProperty("path").GetString())
            .SequenceEqual(["two.txt", "中文 子目录/one.txt"]), "multi-selection keeps every explicit relative path in order");
        var versions = selected.Body.GetProperty("files").EnumerateArray().Select(x => x.GetProperty("selectionVersion").GetString()!).ToArray();
        check(versions[0] != version && versions[1] == version, "each selected file has its own stable version");
        File.SetAttributes(secondPath, FileAttributes.Hidden);
        check((await Send(selection, identity)).Status == 403, "a hidden item rejects the entire selection");
        foreach (string invalid in new[] { folder, Path.Combine(sibling, "hidden.txt"), Path.Combine(folder, "..", "中文 子目录", "one.txt"),
            path + ":stream", "one.txt", @"\\server\share\one.txt", path })
        {
            desktop._paths = [path, invalid];
            var denied = await Send(selection, identity);
            check(denied.Status is 400 or 403 or 404 or 409 && !denied.Body.TryGetProperty("files", out _), "reject mixed, invalid or duplicate selection");
        }
        desktop._paths = [path];
        const string fetch = "/v1/files/fetch";
        object Fetch(object? selectionVersion) => new { rootId, path = relative, selectionVersion };
        async Task<string> Reselect() => (await Send(selection, identity)).Body.GetProperty("files")[0].GetProperty("selectionVersion").GetString()!;
        async Task RejectChanged(string previous, string reason)
        {
            var response = await Send(fetch, Fetch(previous));
            check(response.Status == 409 && !response.Body.GetProperty("success").GetBoolean() &&
                response.Body.TryGetProperty("reselect", out var reselect) && reselect.GetBoolean() &&
                response.Body.GetProperty("message").GetString()!.Contains("重新选择") && !response.Body.TryGetProperty("task", out _) &&
                files.Snapshot().Items.Length == 0, reason);
        }
        var replacement = Path.Combine(folder, "replacement.txt");
        var created = File.GetCreationTimeUtc(path);
        var written = File.GetLastWriteTimeUtc(path);
        File.WriteAllBytes(replacement, [4, 5, 6]);
        File.SetCreationTimeUtc(replacement, created);
        File.SetLastWriteTimeUtc(replacement, written);
        File.Move(replacement, path, overwrite: true);
        var replaced = new FileInfo(path);
        check(replaced.Length == item.GetProperty("size").GetInt64() && replaced.CreationTimeUtc == created && replaced.LastWriteTimeUtc == written,
            "replacement fixture preserves the selected file's size, creation time and last write time");
        await RejectChanged(version, "first fetch rejects same-path same-size replacement with matching creation and write times before staging");

        var beforeEdit = await Reselect();
        await Task.Delay(40); // Let the filesystem clock advance even on coarse Windows timer ticks.
        using (var edit = File.OpenWrite(path)) edit.WriteByte(7);
        File.SetLastWriteTimeUtc(path, written);
        check(File.GetLastWriteTimeUtc(path) == written, "in-place edit restores the previous last write time");
        await RejectChanged(beforeEdit, "fetch rejects same-size in-place edits even with the original write time restored");
        await RejectChanged(versions[0], "another selected file's version cannot be used for this path");

        var beforeMove = await Reselect();
        File.Move(path, replacement);
        await RejectChanged(beforeMove, "a moved selection requests reselection before staging");
        check((await Send(fetch, new { rootId, path = relative })).Status == 404, "ordinary fetch keeps its missing-file response");
        File.Move(replacement, path);
        var current = await Reselect();
        using (File.OpenWrite(path))
            await RejectChanged(current, "an active writer prevents staging and prompts reselection");
        foreach (var invalid in new object?[] { null, "", new string('A', 63), new string('A', 65), new string('a', 64), new string('G', 64), 123, true, new { } })
            check((await Send(fetch, Fetch(invalid))).Status == 400, "malformed selectionVersion rejected: " + JsonSerializer.Serialize(invalid));
        var duplicate = new Dictionary<string, string> { ["rootId"] = rootId, ["path"] = relative, ["selectionVersion"] = "", ["SelectionVersion"] = current };
        check((await Send(fetch, duplicate)).Status == 400 &&
            files.Snapshot().Items.Length == 0, "duplicate version fields cannot override an invalid value or queue a task");
        var fetched = await Send(fetch, Fetch(current));
        var stagedId = fetched.Body.GetProperty("task").GetProperty("id").GetString()!;
        using (var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5)))
        {
            while (files.Get(stagedId, clientId, key).State == "staging") await Task.Delay(10, deadline.Token);
            byte[] expected = [7, 5, 6];
            check(fetched.Status == 200 && files.Get(stagedId, clientId, key).Sha256 == Convert.ToHexString(SHA256.HashData(expected)) &&
                (await files.ReadChunkAsync(stagedId, clientId, key, 0, deadline.Token)).SequenceEqual(expected),
                "fresh selection fetch stages the exact selected bytes with their separate content SHA-256");
        }
        files.Configure(true, shared, false);
        check((await Send(selection, identity)).Status == 403, "browsing revocation blocks selection");
        check((await Send(fetch, Fetch(current))).Status == 403, "selection version preserves browse revocation");
        const string focus = "/v1/files/focus", paste = "/v1/files/paste", copy = "/v1/files/copy-image";
        check((await Send(focus, identity)).Status == 403, "clipboard scope required to capture a focus");
        registry.SetScope(grant.Principal.Id, ControlScope.All);
        files.SetDevicePermissions(clientId, false, false);
        check((await Send(focus, identity)).Status == 403, "upload permission required before focus");
        files.SetDevicePermissions(clientId, true, false);
        check((await Send(focus, new { identity.mode, leaseId, clientId, path })).Status == 400, "focus has no path argument");
        byte[] payload = [1, 2, 3];
        var hash = Convert.ToHexString(SHA256.HashData(payload));
        const string tasks = "/v1/files/tasks";
        var metadata = new { name = "image.png", size = payload.Length, sha256 = hash };
        object Shortcut(string focusId, string? name = null) => new { name = name ?? metadata.name, metadata.size, metadata.sha256, focusId };
        async Task<string> Upload(string? focusId = null, bool complete = true, string? name = null)
        {
            var response = await Send(tasks, focusId is null ? metadata : Shortcut(focusId, name));
            if (response.Status != 200) throw new Exception($"Upload rejected: {response.Status} {response.Body}");
            var task = response.Body.GetProperty("task");
            if (task.TryGetProperty("pasteFocus", out _) || task.TryGetProperty("focusId", out _) || task.TryGetProperty("publishedPath", out _))
                throw new Exception("private upload state leaked");
            var id = task.GetProperty("id").GetString()!;
            await files.AppendAsync(id, clientId, key, 0, payload, default);
            if (complete) await files.CompleteAsync(id, clientId, key, default);
            return id;
        }
        async Task<string> Focus()
        {
            var response = await Send(focus, identity);
            var id = response.Body.GetProperty("focusId").GetString()!;
            check(response.Status == 200 && response.Body.GetProperty("success").GetBoolean() && response.Body.EnumerateObject().Count() == 2 &&
                Guid.TryParseExact(id, "N", out _), "focus returns only an opaque ID even when browsing is disabled");
            return id;
        }
        var old = await Upload();
        var focusId = await Focus();
        check((await Send(tasks, Shortcut("not-a-focus"))).Status == 400 &&
            (await Send(tasks, Shortcut(Guid.NewGuid().ToString("N")))).Status == 409, "bad focus ID cannot silently create a regular upload");
        check((await Send(tasks, new { metadata.name, metadata.size, metadata.sha256, focusId, path })).Status == 400 &&
            (await Send(tasks, JsonSerializer.Serialize(Shortcut(focusId))[..^1] + ",\"FocusId\":\"" + focusId + "\"}")).Status == 400,
            "shortcut task rejects a path and duplicate focus fields");
        check((await Send(tasks, Shortcut(focusId), bearer: legacy)).Status == 403 && files.Snapshot().Items.Count(i => i.Direction == "upload") == 1,
            "legacy or invalid shortcut creation leaves no extra task");
        var taskId = await Upload(focusId, complete: false);
        var request = new { identity.mode, leaseId, clientId, focusId, taskId };
        const string reveal = "/v1/files/reveal", copyPath = "/v1/files/copy-path";
        var locate = new { identity.mode, leaseId, clientId, taskId };
        var queued = new { metadata.name, metadata.size, metadata.sha256, leaseId };
        async Task<string> QueueInSession(string lease)
        {
            var response = await Send(tasks, queued with { leaseId = lease });
            var task = response.Body.GetProperty("task");
            var id = task.GetProperty("id").GetString()!;
            await files.AppendAsync(id, clientId, key, 0, payload, default);
            var upload = await files.CompleteAsync(id, clientId, key, default);
            check(upload.PasteFocus is null && !task.ToString().Contains(lease) && !JsonSerializer.Serialize(upload).Contains(lease),
                "lease-only upload never persists the lease or acquires a paste target");
            return id;
        }
        check((await Send(reveal, locate)).Status == 409 && (await Send(copyPath, locate)).Status == 409,
            "desktop file actions wait for final upload publication");
        check((await Send(reveal, request)).Status == 400 && (await Send(copyPath, new { identity.mode, clientId, leaseId, taskId, path })).Status == 400 &&
            (await Send(reveal, locate with { taskId = path })).Status == 400, "desktop file actions accept only session and task ID");
        check((await Send(reveal, locate with { leaseId = "other-lease" })).Status == 403 &&
            (await Send(copyPath, locate, "bad-key")).Status == 403 && (await Send(reveal, locate, bearer: legacy)).Status == 403,
            "desktop file actions require the original lease, credential and file key");
        check((await Send(tasks, new { metadata.name, metadata.size, metadata.sha256, leaseId, focusId })).Status == 400 &&
            (await Send(tasks, new { metadata.name, metadata.size, metadata.sha256, leaseId, path })).Status == 400 &&
            (await Send(tasks, queued with { leaseId = "" })).Status == 400 &&
            (await Send(tasks, JsonSerializer.Serialize(queued)[..^1] + ",\"LeaseId\":\"" + leaseId + "\"}")).Status == 400,
            "lease-only creation rejects ambiguous metadata, paths and malformed leases");
        var manualTask = await QueueInSession(leaseId);
        var manualLocate = locate with { taskId = manualTask };
        var located = await Send(reveal, manualLocate);
        var copied = await Send(copyPath, manualLocate);
        check(located.Status == 200 && copied.Status == 200 && desktop._reveals == 1 && desktop._copiedPaths == 1 &&
            !located.Body.ToString().Contains(shared) &&
            !copied.Body.ToString().Contains(shared) && (await Send(paste, request with { taskId = manualTask })).Status == 409,
            "explicit path actions are available without capturing a focus and return no local path");
        check((await Send(reveal, locate with { taskId = old })).Status == 409 &&
            (await Send(copyPath, locate with { taskId = await QueueInSession("stale-lease") })).Status == 409,
            "ordinary and stale-lease uploads reach the inbox without granting desktop actions");
        check((await Send(paste, new { identity.mode, leaseId, clientId, focusId, taskId, path })).Status == 400 &&
            (await Send(copy, request with { taskId = path })).Status == 400, "paste and copy reject any supplied path");
        check((await Send(paste, request with { leaseId = "wrong-lease" })).Status == 403 &&
            (await Send(copy, request, "invalid")).Status == 403, "both desktop writes require lease and file credentials");
        check((await Send(paste, request)).Status == 409, "all bytes received is not a completed upload");
        check((await Send(paste, request with { taskId = old })).Status == 409, "old upload cannot be attached to a new focus");
        var downloadId = files.Snapshot().Items.Single(i => i.Direction == "download").Id;
        check((await Send(paste, request with { taskId = downloadId })).Status == 403, "download cannot be used as a paste task");
        var ordinary = await Upload();
        check(files.Get(ordinary, clientId, key).PasteFocus is null && (await Send(copy, request with { taskId = ordinary })).Status == 409 &&
            (await Send(paste, request with { taskId = ordinary })).Status == 409, "ordinary upload on the same credential during multi-select never inherits focus");
        try { files.UploadSession(clientId, key, "different-credential", focusId); throw new Exception("different credential accepted"); }
        catch (TransferError ex) when (ex.Status == 403) { check(true, "only the focus credential can bind a shortcut task"); }
        var completed = await files.CompleteAsync(taskId, clientId, key, default);
        check(completed.PasteFocus == focusId && !JsonSerializer.Serialize(completed).Contains(focusId), "explicit focus survives completion only in memory");
        var sid = desktop._sid;
        desktop._sid = "other-user";
        check((await Send(paste, request)).Status == 409 && (await Send(tasks, Shortcut(focusId))).Status == 409, "computer user must match at creation and paste");
        desktop._sid = sid;
        var changed = await Upload(focusId);
        File.WriteAllBytes(files.Get(changed, clientId, key).PublishedPath!, [3, 2, 1]);
        check((await Send(paste, request with { taskId = changed })).Status == 409 && desktop._writes == 0,
            "changed file with identical length fails before any desktop write");
        check((await Send(reveal, locate with { taskId = changed })).Status == 409 &&
            (await Send(copyPath, locate with { taskId = changed })).Status == 409,
            "both path actions reject same-size edits");
        check((await Send(reveal, locate)).Status == 200 && (await Send(copyPath, locate)).Status == 200 &&
            files.Get(taskId, clientId, key).PasteFocus == focusId, "path actions do not consume a pending paste");
        // Identical messages: only the helper's structured flags may change the offered action.
        const string rejection = "fixture rejection";
        var unsupported = await Upload(focusId, name: "unsupported.txt");
        desktop._pasteRejection = new(Error: rejection, PasteUnavailable: true);
        var blocked = await Send(paste, request with { taskId = unsupported });
        check(Unavailable(blocked, 409) && blocked.Body.GetProperty("message").GetString() == rejection &&
            desktop._writes == 0 && files.Get(unsupported, clientId, key).PasteFocus == focusId,
            "untargetable non-image returns 409 pasteUnavailable without a write or consumed grant");
        var second = await Upload(focusId, name: "refocus.txt");
        desktop._pasteRejection = new(Error: rejection, CanCopyImage: true);
        var manual = await Send(paste, request);
        check(manual.Status == 409 && !manual.Body.GetProperty("success").GetBoolean() && manual.Body.GetProperty("canCopyImage").GetBoolean() &&
            !manual.Body.TryGetProperty("pasteUnavailable", out _) && desktop._writes == 0,
            "virtual editor offers explicit manual copy without an automatic write");
        check((await Send(copy, request)).Status == 200 && desktop._writes == 1, "explicit copy uses the same one-shot upload grant");
        check((await Send(reveal, locate)).Status == 200 && (await Send(copyPath, locate)).Status == 200,
            "completed path actions survive a used grant without restoring it");
        static bool Unavailable((int Status, JsonElement Body) result, int status) => result.Status == status &&
            !result.Body.GetProperty("success").GetBoolean() && result.Body.GetProperty("pasteUnavailable").GetBoolean() &&
            !result.Body.TryGetProperty("canCopyImage", out _);
        check(Unavailable(await Send(copy, request), 409) && Unavailable(await Send(paste, request), 409), "copy consumes paste as well");
        check(files.Get(taskId, clientId, key).PasteFocus is null && files.Get(second, clientId, key).PasteFocus == focusId,
            "copy clears only the selected task, not the whole focus");
        request = request with { taskId = second };
        desktop._pasteRejection = new(Error: rejection);
        var refocus = await Send(paste, request);
        check(refocus.Status == 409 && !refocus.Body.GetProperty("success").GetBoolean() && refocus.Body.GetProperty("message").GetString() == rejection &&
            !refocus.Body.TryGetProperty("pasteUnavailable", out _) && !refocus.Body.TryGetProperty("canCopyImage", out _) &&
            desktop._writes == 1 && files.Get(second, clientId, key).PasteFocus == focusId,
            "focus change alone leaves the same non-image task retryable without offering image copy");
        desktop._pasteRejection = null;
        var third = await Upload(focusId);
        var owner = desktop.Owner(new(grant.Principal.Id, leaseId, clientId));
        foreach (var switched in new[] { owner with { Generation = owner.Generation + 1 }, owner with { Desktop = 2 }, owner with { Engine = 222 } })
        {
            try { using var unexpected = await files.OpenUploadAsync(switched, key, focusId, second, default); throw new Exception("switched owner accepted"); }
            catch (TransferError ex) when (ex.Status == 409) { check(true, "focus rejects changed session generation, desktop or engine"); }
        }
        using (var pending = await files.OpenUploadAsync(owner, key, focusId, second, default))
        {
            check((await Send(paste, request)).Status == 200 && desktop._writes == 2, "same focus and task paste successfully after refocusing");
            try { files.VerifyUpload(owner, key, pending, consume: true); throw new Exception("second confirmation accepted"); }
            catch (TransferError ex) when (ex.Status == 409) { check(true, "two outstanding checks cannot confirm the same task twice"); }
        }
        check((await Send(paste, request)).Status == 409 && (await Send(copy, request)).Status == 409, "paste consumes both actions on this task only");
        check((await Send(paste, request with { taskId = third })).Status == 200 && desktop._writes == 3,
            "third upload created after manual copy uses the same focus even after another paste");
        var copyFirst = await Upload(focusId);
        var copySecond = await Upload(focusId);
        check((await Send(copy, request with { taskId = copyFirst })).Status == 200 &&
            (await Send(copy, request with { taskId = copySecond })).Status == 200 && desktop._writes == 5,
            "two different images support separate manual copies on the same focus");
        foreach (int status in new[] { 409, 504 })
        {
            var failed = await Upload(focusId);
            desktop._writeFailure = status;
            check(Unavailable(await Send(paste, request with { taskId = failed }), status) &&
                Unavailable(await Send(copy, request with { taskId = failed }), 409), "failed confirmed writes retire just this file");
            desktop._writeFailure = 0;
            check((await Send(reveal, locate with { taskId = failed })).Status == 200, "failed paste preserves file location");
        }
        var unconsumed = await Upload(focusId);
        async Task<(string focusId, string taskId)> Fresh()
        {
            var id = await Focus();
            return (id, await Upload(id));
        }
        var fresh = await Fresh();
        request = request with { focusId = fresh.focusId, taskId = fresh.taskId };
        check((await Send(tasks, Shortcut(focusId))).Status == 409 && (await Send(paste, request with { taskId = unconsumed })).Status == 409 &&
            Unavailable(await Send(copy, request with { focusId = focusId, taskId = unconsumed }), 409), "new focus replaces the batch without adopting previous tasks");
        check((await Send(reveal, locate)).Status == 200 && (await Send(copyPath, manualLocate)).Status == 200,
            "a later focus does not hide this lease's finished uploads");
        registry.SetScope(grant.Principal.Id, ControlScope.Remote | ControlScope.Files);
        check((await Send(reveal, locate)).Status == 409 && (await Send(copyPath, manualLocate)).Status == 403,
            "authorization changes invalidate previous uploaded file actions");
        var noClipboard = locate with { taskId = await QueueInSession(leaseId) };
        check((await Send(reveal, noClipboard)).Status == 200 && (await Send(copyPath, noClipboard)).Status == 403,
            "revealing a received file requires no clipboard access, copying the path does");
        check((await Send(paste, request)).Status == 403 && (await Send(copy, request)).Status == 403 &&
            (await Send(tasks, Shortcut(request.focusId))).Status == 403, "clipboard revocation blocks both writes and shortcut creation");
        check(files.Get(await Upload(), clientId, key).PasteFocus is null, "clipboard revocation does not change ordinary file upload");
        registry.SetScope(grant.Principal.Id, ControlScope.All);
        check((await Send(paste, request)).Status == 409, "restoring scope does not restore old focus");
        fresh = await Fresh();
        request = request with { focusId = fresh.focusId, taskId = fresh.taskId };
        files.SetDevicePermissions(clientId, false, false);
        files.SetDevicePermissions(clientId, true, false);
        check((await Send(reveal, locate with { taskId = request.taskId })).Status == 409 &&
            (await Send(copy, request)).Status == 409, "regranting upload invalidates previous focus and file actions");
        fresh = await Fresh();
        request = request with { focusId = fresh.focusId, taskId = fresh.taskId };
        files.Configure(true, shared, true);
        check((await Send(copyPath, locate with { taskId = request.taskId })).Status == 409 &&
            (await Send(paste, request)).Status == 409, "file settings change invalidates a pending paste and path actions");
        var expired = files.RememberFocus(desktop.Owner(owner.Session), key, "expired", DateTimeOffset.UtcNow.AddMinutes(-2));
        check((await Send(copy, request with { focusId = expired })).Status == 409 && (await Send(tasks, Shortcut(expired))).Status == 409,
            "expired focus rejected at creation and use");
        fresh = await Fresh();
        request = request with { focusId = fresh.focusId, taskId = fresh.taskId };
        desktop._now = desktop._now.AddSeconds(26);
        check((await Send(focus, identity)).Status == 403 && (await Send(paste, request)).Status == 403 && desktop._writes == 5 &&
            (await Send(tasks, Shortcut(request.focusId))).Status == 403, "expired heartbeat prevents focus, attachment and paste");
        check((await Send(selection, identity)).Status == 403 && (await Send(reveal, locate with { taskId = request.taskId })).Status == 403,
            "expired streaming heartbeat rejected");
        desktop._live.Prepare(leaseId, clientId, desktop._now);
        desktop._live.Heartbeat(leaseId, clientId, true, desktop._now);
        check((await Send(tasks, Shortcut(request.focusId))).Status == 409 && (await Send(copy, request)).Status == 409,
            "a new session reusing lease and client IDs cannot attach to a previous focus");
        check((await Send(reveal, locate with { taskId = request.taskId })).Status == 409 &&
            (await Send(copyPath, locate with { taskId = request.taskId })).Status == 409,
            "reusing the same lease and client IDs cannot recover prior desktop file actions");
    }
}
