package com.limelight.streamhub;

import android.util.Base64;
import org.json.JSONObject;
import java.io.EOFException;
import java.io.IOException;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/** HTTPS is authenticated by the certificate fingerprint transferred with the PC binding code. */
public final class HubControlClient {
    private final OkHttpClient client;
    private final String host, token;
    private final int port;

    public HubControlClient(String host, String invitation) throws Exception {
        this.host = host.trim();
        JSONObject code =
                new JSONObject(
                        new String(
                                Base64.decode(invitation.trim(), Base64.URL_SAFE | Base64.NO_WRAP),
                                StandardCharsets.UTF_8));
        if (code.getInt("v") != 1) throw new IOException("绑定码版本不支持，请更新两端。");
        port = code.getInt("port");
        token = code.getString("token");
        final String pin = code.getString("pin").toUpperCase(Locale.ROOT);
        if (port < 1
                || port > 65535
                || !pin.matches("[A-F0-9]{64}")
                || !token.matches("[A-Fa-f0-9]{64}")) throw new IOException("绑定码不完整，请重新复制。");
        X509TrustManager trust =
                new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType)
                            throws CertificateException {
                        throw new CertificateException("不接受客户端证书");
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType)
                            throws CertificateException {
                        try {
                            if (chain == null || chain.length == 0)
                                throw new CertificateException("未收到电脑证书。");
                            if (!MessageDigest.isEqual(
                                    pin.getBytes(StandardCharsets.US_ASCII),
                                    hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()))
                                            .getBytes(StandardCharsets.US_ASCII))) {
                                android.util.Log.i("HubConnection", "event=control-tls-check pinMatch=false");
                                throw new HubTransportProbe.PinMismatch();
                            }
                            android.util.Log.i("HubConnection", "event=control-tls-check pinMatch=true");
                            chain[0].checkValidity();
                            android.util.Log.i("HubConnection", "event=control-tls-check validity=ok");
                        } catch (CertificateException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new CertificateException("电脑证书校验失败", e);
                        }
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                };
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[] {trust}, new SecureRandom());
        client =
                new OkHttpClient.Builder()
                        .proxy(java.net.Proxy.NO_PROXY)
                        .sslSocketFactory(ssl.getSocketFactory(), trust)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .hostnameVerifier((hostname, session) -> hostname.equals(this.host))
                        .connectTimeout(4, TimeUnit.SECONDS)
                        .readTimeout(12, TimeUnit.SECONDS)
                        .writeTimeout(10, TimeUnit.SECONDS)
                        .callTimeout(18, TimeUnit.SECONDS)
                        .build();
    }

    public static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(Locale.ROOT, "%02X", b));
        return text.toString();
    }

    public void cancel() {
        client.dispatcher().cancelAll();
    }

    static HubFileRetryPolicy.HttpFailure httpFailure(int status, String text, String fallback) {
        String message = fallback + "（" + status + "）。";
        try {
            String parsed = new JSONObject(text).optString("message", "");
            if (!parsed.isEmpty()) message = parsed;
        } catch (Exception ignored) {
        }
        return new HubFileRetryPolicy.HttpFailure(status, message, text);
    }

    // Only the file worker can reconcile a lost acknowledgement with the host's committed offset.
    private static RequestBody fileWrite(byte[] bytes, MediaType type) {
        return new RequestBody() {
            @Override public MediaType contentType() { return type; }
            @Override public long contentLength() { return bytes.length; }
            @Override public boolean isOneShot() { return true; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(bytes); }
        };
    }

    private static HubFileRetryPolicy.HttpFailure fileHttpFailure(Response response, String fallback) {
        try {
            return httpFailure(response.code(), response.body() == null ? "" : response.body().string(), fallback);
        } catch (IOException interrupted) {
            // A truncated error body must not turn a denial or offset conflict into a retry.
            HubFileRetryPolicy.HttpFailure failure = httpFailure(response.code(), "", fallback);
            failure.initCause(interrupted);
            return failure;
        }
    }

    private static IOException fileReadFailure(IOException error) {
        // OkHttp 4 reports early EOF differently in response headers and fixed-length bodies.
        if ((error.getClass() == IOException.class && error.getCause() instanceof EOFException)
                || (error instanceof ProtocolException && "unexpected end of stream".equals(error.getMessage()))) {
            EOFException truncated = new EOFException("电脑响应中断，请检查网络并核对传输进度后继续。");
            truncated.initCause(error);
            return truncated;
        }
        return error;
    }

    public JSONObject fileJson(String path, JSONObject body, String clientId, String key)
            throws Exception {
        Request.Builder request = fileRequest(path, clientId, key);
        if (path.startsWith("files/tasks/") && path.endsWith("/complete"))
            request.header("X-StreamHub-Completion", "async-v1");
        if (body != null)
            request.post(fileWrite(body.toString().getBytes(StandardCharsets.UTF_8),
                    MediaType.parse("application/json; charset=utf-8")));
        try (Response response = client.newCall(request.build()).execute()) {
            if (!response.isSuccessful()) throw fileHttpFailure(response, "文件请求未完成");
            if (response.body() == null) throw new IOException("电脑未返回文件结果。");
            JSONObject result = new JSONObject(response.body().string());
            if (!result.optBoolean("success"))
                throw new HubFileRetryPolicy.HttpFailure(
                        response.code(), result.optString("message", "文件请求未完成。"));
            return result;
        } catch (IOException error) {
            throw fileReadFailure(error);
        }
    }

    public byte[] fileData(String id, long offset, byte[] upload, String clientId, String key)
            throws Exception {
        if (!id.matches("[A-Za-z0-9_-]{8,128}") || offset < 0)
            throw new IOException("文件任务或分块位置无效。");
        Request.Builder request =
                fileRequest("files/tasks/" + id + "/data", clientId, key)
                        .header("X-Offset", Long.toString(offset));
        if (upload != null) {
            if (upload.length < 1 || upload.length > 256 * 1024) throw new IOException("文件块长度无效。");
            request.put(fileWrite(upload, MediaType.parse("application/octet-stream")));
        }
        try (Response response = client.newCall(request.build()).execute()) {
            if (!response.isSuccessful()) throw fileHttpFailure(response, "文件块请求失败");
            if (response.body() == null) throw new IOException("文件块为空。");
            if (upload != null) {
                JSONObject result = new JSONObject(response.body().string());
                if (!result.optBoolean("success")) throw new IOException("分块未确认。");
                return new byte[0];
            }
            if (response.body().contentLength() < 0 || response.body().contentLength() > 256 * 1024)
                throw new IOException("电脑文件块长度无效。");
            return response.body().bytes();
        } catch (IOException error) {
            throw fileReadFailure(error);
        }
    }

    private Request.Builder fileRequest(String path, String clientId, String key) {
        return new Request.Builder()
                .url(
                        new okhttp3.HttpUrl.Builder()
                                .scheme("https")
                                .host(host)
                                .port(port)
                                .addPathSegments("v1/" + path)
                                .build())
                .header("Authorization", "Bearer " + token)
                .header("X-StreamHub-Client", clientId)
                .header("X-StreamHub-Key", key);
    }

    /** Frequent background polls keep a short timeout independent of discovery. */
    public JSONObject probeInfo() throws Exception {
        return probeInfo(2000, 3000);
    }

    /** Discovery stays within its caller's remaining deadline. */
    public JSONObject probeInfo(long maximumMs) throws Exception {
        if (maximumMs <= 0) throw new IOException("Address discovery deadline expired.");
        long totalMs = Math.min(maximumMs, 6000);
        return probeInfo(Math.min(totalMs, 4000), totalMs);
    }

    JSONObject probeInfo(long connectMs, long totalMs) throws Exception {
        if (connectMs <= 0 || connectMs > totalMs || totalMs > 6000)
            throw new IOException("Invalid address discovery budget.");
        ProbeTiming timing = new ProbeTiming(HubRoutes.type(host));
        OkHttpClient transport = client.newBuilder()
                .eventListener(timing)
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(totalMs, TimeUnit.MILLISECONDS)
                .callTimeout(totalMs, TimeUnit.MILLISECONDS)
                .build();
        try {
            return request("info", null, transport);
        } catch (SocketTimeoutException error) {
            // Read and TLS timeouts did not hit the shorter TCP limit. Do not replay them.
            if (connectMs < totalMs && "tcp".equals(timing.stage)) throw new ProbeConnectTimeout(error);
            throw error;
        }
    }

    static final class ProbeConnectTimeout extends SocketTimeoutException {
        ProbeConnectTimeout(SocketTimeoutException cause) {
            super("局域网或异地地址连接超时。");
            initCause(cause);
        }
    }

    /** Phase-only evidence keeps credentials and discovered addresses out of logs. */
    private static final class ProbeTiming extends okhttp3.EventListener {
        private static final java.util.concurrent.atomic.AtomicLong nextId =
                new java.util.concurrent.atomic.AtomicLong();
        private final long id = nextId.incrementAndGet();
        private final long started = System.nanoTime();
        private final String route;
        private String stage = "start";

        ProbeTiming(String route) {
            this.route = route;
        }

        private void record(String phase, IOException error) {
            android.util.Log.i("HubConnection", "event=control-http-phase callId=" + id
                    + " route=" + route + " phase=" + phase + " stage=" + stage
                    + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    + (error == null ? "" : " errorType=" + error.getClass().getSimpleName()));
        }

        @Override public void callStart(okhttp3.Call call) {
            record("start", null);
        }

        @Override public void connectStart(okhttp3.Call call,
                java.net.InetSocketAddress address, java.net.Proxy proxy) {
            stage = "tcp";
            record("tcp-start", null);
        }

        @Override public void secureConnectStart(okhttp3.Call call) {
            stage = "tls";
            record("tls-start", null);
        }

        @Override public void secureConnectEnd(okhttp3.Call call, okhttp3.Handshake handshake) {
            stage = "tls-complete";
            record("tls-end", null);
        }

        @Override public void connectFailed(okhttp3.Call call,
                java.net.InetSocketAddress address, java.net.Proxy proxy,
                okhttp3.Protocol protocol, IOException error) {
            record("connect-failed", error);
        }

        @Override public void connectionAcquired(okhttp3.Call call, okhttp3.Connection connection) {
            stage = "http";
            record("connection-acquired", null);
        }

        @Override public void requestHeadersEnd(okhttp3.Call call, Request request) {
            stage = "response";
            record("request-sent", null);
        }

        @Override public void responseHeadersEnd(okhttp3.Call call, Response response) {
            stage = "body";
            record("response-headers", null);
        }

        @Override public void callEnd(okhttp3.Call call) {
            record("done", null);
        }

        @Override public void callFailed(okhttp3.Call call, IOException error) {
            record("failed", error);
        }
    }

    public JSONObject request(String path, JSONObject body) throws Exception {
        return request(path, body, client);
    }

    /** Keep periodic lease work bounded so one stalled request cannot hide later heartbeats. */
    public JSONObject requestLease(String path, JSONObject body) throws Exception {
        return request(
                path,
                body,
                client.newBuilder()
                        .connectTimeout(2, TimeUnit.SECONDS)
                        .readTimeout(3, TimeUnit.SECONDS)
                        .callTimeout(3, TimeUnit.SECONDS)
                        .build());
    }

    static final int SESSION_END_TIMEOUT_MS = 8000;
    private static final int END_CONNECT_MS = 2000;

    // TCP can succeed while TLS stalls. Stop the timer before sending the request so
    // the computer still has the full remaining call budget to acknowledge release.
    private static final class EndConnectDeadline extends okhttp3.EventListener implements AutoCloseable {
        private final Timer timer = new Timer("InPalm-EndConnect", true);
        private boolean finished;
        private volatile boolean expired;

        @Override public void callStart(okhttp3.Call call) {
            timer.schedule(new TimerTask() {
                @Override public void run() {
                    synchronized (EndConnectDeadline.this) {
                        if (finished) return;
                        expired = true;
                    }
                    call.cancel();
                }
            }, END_CONNECT_MS);
        }

        @Override public void connectionAcquired(okhttp3.Call call, okhttp3.Connection connection) {
            close();
        }

        @Override public synchronized void close() {
            finished = true;
            timer.cancel();
        }
    }

    /** Backend release includes an acknowledged close and a positive idle probe. */
    public JSONObject requestSessionEnd(JSONObject body) throws Exception {
        return requestSessionEnd(body, false);
    }

    JSONObject requestSessionEnd(JSONObject body, boolean stalled) throws Exception {
        OkHttpClient.Builder transport = client.newBuilder()
                .connectTimeout(END_CONNECT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(SESSION_END_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(SESSION_END_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        JSONObject answer;
        EndConnectDeadline deadline = stalled ? new EndConnectDeadline() : null;
        try (EndConnectDeadline guard = deadline) {
            if (guard != null) transport.eventListener(guard);
            answer = request("session/end", body, transport.build());
        } catch (IOException error) {
            if (deadline == null || !deadline.expired) throw error;
            SocketTimeoutException timeout = new SocketTimeoutException("Session end connection timed out");
            timeout.initCause(error);
            throw timeout;
        }
        if (body.optBoolean("endBackend")) HubSessionEndQueue.confirmReceipt(body, answer);
        return answer;
    }

    /** Bounded independently from preparation, requests and cleanup. */
    public JSONObject requestHeartbeat(JSONObject body) throws Exception {
        return request(
                "session/heartbeat",
                body,
                client.newBuilder()
                        .connectTimeout(1, TimeUnit.SECONDS)
                        .readTimeout(1500, TimeUnit.MILLISECONDS)
                        .callTimeout(1500, TimeUnit.MILLISECONDS)
                        .build());
    }

    /** Execute one explicit clipboard action during the authenticated stream lease. */
    public JSONObject clipboard(
            String mode, String leaseId, String clientId, String action, JSONObject payload)
            throws Exception {
        if (!("remote".equals(mode) || "tablet".equals(mode))
                || leaseId == null
                || leaseId.isEmpty()
                || clientId == null
                || clientId.isEmpty()
                || !("get".equals(action) || "set".equals(action))
                || ("set".equals(action) != (payload != null))) throw new IOException("剪贴板会话参数无效。");
        JSONObject body =
                new JSONObject()
                        .put("mode", mode)
                        .put("leaseId", leaseId)
                        .put("clientId", clientId)
                        .put("action", action);
        if (payload != null) body.put("payload", payload);
        return request("clipboard", body);
    }

    private JSONObject request(String path, JSONObject body, OkHttpClient transport)
            throws Exception {
        return request(path, body, transport, -1);
    }

    JSONObject awaitJobChange(String jobId, int stageVersion) throws Exception {
        return request("jobs/" + jobId, null, client, stageVersion);
    }

    private JSONObject request(String path, JSONObject body, OkHttpClient transport, int stageVersion)
            throws Exception {
        okhttp3.HttpUrl url =
                new okhttp3.HttpUrl.Builder()
                        .scheme("https")
                        .host(host)
                        .port(port)
                        .addPathSegments("v1/" + path)
                        .build();
        Request.Builder request =
                new Request.Builder().url(url).header("Authorization", "Bearer " + token);
        if (stageVersion >= 0)
            request.header("X-StreamHub-Stage-Version", Integer.toString(stageVersion));
        if (body != null)
            request.post(
                    RequestBody.create(
                            body.toString(), MediaType.parse("application/json; charset=utf-8")));
        try (Response response = transport.newCall(request.build()).execute()) {
            if (!response.isSuccessful())
                throw httpFailure(
                        response.code(),
                        response.body() == null ? "" : response.body().string(),
                        "电脑请求未完成");
            if (response.body() == null) throw new IOException("电脑没有返回结果。");
            JSONObject data = new JSONObject(response.body().string());
            if (!data.optBoolean("success"))
                throw new HubFileRetryPolicy.HttpFailure(
                        response.code(),
                        data.optString("message", "电脑请求未完成（" + response.code() + "）。"));
            return data;
        }
    }
}
