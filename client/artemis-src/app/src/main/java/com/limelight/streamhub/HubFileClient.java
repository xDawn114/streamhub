package com.limelight.streamhub;

import android.content.Context;
import android.os.Build;
import android.util.Base64;
import org.json.JSONObject;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;

/** Uses the exact same pin/secret and NO_PROXY transport as the product control API. */
public final class HubFileClient {
    private final HubStore store;
    private volatile HubControlClient control;
    private volatile OkHttpClient pasteClient;
    private String sessionHost;
    private volatile boolean cancelled;
    private boolean browseSupported, rootsSupported;

    public boolean supportsRoots() {
        return rootsSupported;
    }

    public boolean supportsBrowse() {
        return browseSupported;
    }

    private final String revision, transportRevision;

    public HubFileClient(Context context) {
        store = new HubStore(context);
        revision = store.get("bindingRevision", "");
        transportRevision = store.get("transportRevision", "");
    }

    public void cancel() {
        cancelled = true;
        HubControlClient active = control;
        if (active != null) active.cancel();
        OkHttpClient paste = pasteClient;
        if (paste != null) paste.dispatcher().cancelAll();
    }

    boolean isCurrent() {
        return !cancelled
                && revision.equals(store.get("bindingRevision", ""))
                && transportRevision.equals(store.get("transportRevision", ""));
    }

    public void check() {
        if (!transportRevision.equals(store.get("transportRevision", "")))
            throw new CancellationException("连接通道已改变，请重新打开文件页面。");
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new CancellationException("传输已暂停，可继续。");
        if (!revision.equals(store.get("bindingRevision", "")))
            throw new CancellationException("电脑绑定已改变，请重新打开文件页面。");
    }

    // Lease operations must use the stream's pinned host, not a discovery winner.
    void connectSession(String host) throws Exception {
        check();
        if (control == null) {
            control = new HubControlClient(host, store.invitation());
            sessionHost = host.trim();
        }
        check();
    }

    public void connect() throws Exception {
        check();
        final String trust = store.invitation(), expected = store.get("deviceId", "");
        HubProbeRace.Match<JSONObject> match;
        try {
            match =
                    HubTransportProbe.first(
                            store.candidates("auto"),
                            host -> {
                                HubControlClient probe = new HubControlClient(host, trust);
                                try {
                                    JSONObject info = probe.probeInfo();
                                    if (!expected.equals(info.optString("deviceId")))
                                        throw new IOException("这不是已绑定电脑。");
                                    JSONObject caps = info.optJSONObject("capabilities");
                                    if (caps == null || !caps.optBoolean("fileTransfer"))
                                        throw new IOException("电脑端尚未支持文件传输，请更新后重试。");
                                    return caps;
                                } finally {
                                    probe.cancel();
                                }
                            },
                            () -> cancelled,
                            6000);
        } catch (IOException error) {
            throw new HubFileRetryPolicy.DiscoveryFailure(error);
        }
        check();
        control = new HubControlClient(match.host, trust);
        browseSupported = match.value.optBoolean("fileBrowse");
        rootsSupported = match.value.optBoolean("fileRoots");
    }

    public JSONObject register() throws Exception {
        check();
        return control.fileJson(
                "files/register",
                new JSONObject()
                        .put("clientId", store.clientId())
                        .put("name", Build.MODEL)
                        .put("key", store.fileKey()),
                store.clientId(),
                store.fileKey());
    }

    public JSONObject json(String path, JSONObject body) throws Exception {
        check();
        if ("paste".equals(path) || "copy-image".equals(path)
                || "reveal".equals(path) || "copy-path".equals(path)) return postPaste(path, body);
        return control.fileJson("files/" + path, body, store.clientId(), store.fileKey());
    }

    // Desktop actions are one-shot. A lost response may follow a successful operation.
    private JSONObject postPaste(String path, JSONObject body) throws Exception {
        if (sessionHost == null || !store.clientId().equals(body.optString("clientId")))
            throw new IOException("请在原远控会话中操作。");
        JSONObject code = new JSONObject(new String(Base64.decode(store.invitation().trim(),
                Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8));
        String pin = code.getString("pin"), token = code.getString("token");
        if (code.getInt("v") != 1 || !pin.matches("[a-fA-F0-9]{64}") || !token.matches("[a-fA-F0-9]{64}"))
            throw new IOException("电脑绑定信息无效。");
        if (pasteClient == null) {
            HubLocalBinding.PinTrust trust = new HubLocalBinding.PinTrust(pin);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[] {trust}, null);
            pasteClient = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                    .sslSocketFactory(tls.getSocketFactory(), trust)
                    .hostnameVerifier((hostname, session) -> sessionHost.equals(hostname))
                    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                    .connectTimeout(4, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
                    .callTimeout(18, TimeUnit.SECONDS).build();
        }
        HttpUrl url = new HttpUrl.Builder().scheme("https").host(sessionHost).port(code.getInt("port"))
                .addPathSegments("v1/files").addPathSegment(path).build();
        Request request = new Request.Builder().url(url).header("Authorization", "Bearer " + token)
                .header("X-StreamHub-Client", store.clientId()).header("X-StreamHub-Key", store.fileKey())
                .post(RequestBody.create(body.toString(), MediaType.parse("application/json; charset=utf-8")))
                .build();
        check();
        try (Response response = pasteClient.newCall(request).execute()) {
            return pasteResult(response.code(), response.body() == null ? "" : response.body().string());
        }
    }

    static JSONObject pasteResult(int status, String text) throws Exception {
        if (status < 200 || status >= 300)
            throw new HubFileRetryPolicy.HttpFailure(status, "电脑未确认操作，请检查接收目录。", text);
        JSONObject result = new JSONObject(text);
        if (!Boolean.TRUE.equals(result.opt("success"))) throw new IOException("电脑未确认操作。");
        return result;
    }

    public byte[] data(String id, long offset, byte[] upload) throws Exception {
        check();
        return control.fileData(id, offset, upload, store.clientId(), store.fileKey());
    }
}
