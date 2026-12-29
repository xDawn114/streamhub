package com.limelight.nvstream.http;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;
import org.xmlpull.v1.XmlPullParserException;

import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class NvHttpStartupTimingTest {
    private final IOException failure = new IOException("private-error");
    private final List<Integer> connects = new ArrayList<>();
    private final List<Integer> reads = new ArrayList<>();
    private final List<String> requests = new ArrayList<>();
    private String xml = "<root status_code=\"200\"><appversion>1</appversion></root>";

    @Before public void clearLogs() { ShadowLog.clear(); }

    private static void advance(int ms) { ShadowSystemClock.advanceBy(Duration.ofMillis(ms)); }

    private static String onlyLog() {
        List<ShadowLog.LogItem> logs = ShadowLog.getLogsForTag("HubStartup");
        assertEquals(1, logs.size());
        return logs.get(0).msg;
    }

    @Test public void splitsTlsAndHeaderWaitWithoutRecordingRequestOrResponseText() {
        EventListener timing = NvHTTP.StartupTiming.forPath("launch");
        Request request = new Request.Builder().url("https://example.invalid/launch?rikey=private-key").build();
        Response response = new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(403).message("private-message").build();
        timing.callStart(null);
        advance(2);
        timing.connectStart(null, null, null);
        advance(12);
        timing.secureConnectStart(null);
        advance(34);
        timing.secureConnectEnd(null, null);
        timing.connectEnd(null, null, null, null);
        advance(1);
        timing.requestHeadersEnd(null, request);
        advance(56);
        timing.responseHeadersEnd(null, response);
        advance(7);
        timing.responseBodyEnd(null, 123);
        timing.callEnd(null);
        assertEquals("event=media-http route=launch connects=1 tcpMs=12 tlsMs=34 headersMs=56 bodyMs=7 "
                + "elapsedMs=112 httpCode=403 ioFailure=none", onlyLog());
    }

    @Test public void failedConnectsKeepSeparateTcpAndTlsTimeAcrossAttempts() {
        EventListener timing = NvHTTP.StartupTiming.forPath("serverinfo");
        timing.callStart(null);
        timing.connectStart(null, null, null);
        advance(5);
        timing.connectFailed(null, null, null, null, failure);
        advance(3);
        timing.connectStart(null, null, null);
        advance(6);
        timing.secureConnectStart(null);
        advance(40);
        timing.connectFailed(null, null, null, null, failure);
        timing.callFailed(null, failure);
        assertEquals("event=media-http route=serverinfo connects=2 tcpMs=11 tlsMs=40 headersMs=-1 bodyMs=-1 "
                + "elapsedMs=54 httpCode=-1 ioFailure=TLS", onlyLog());
    }

    @Test public void responseTimeoutDoesNotInventConnectOrBodyTime() {
        EventListener timing = NvHTTP.StartupTiming.forPath("resume");
        timing.callStart(null);
        timing.requestHeadersEnd(null, null);
        advance(7000);
        timing.responseFailed(null, failure);
        timing.callFailed(null, failure);
        assertEquals("event=media-http route=resume connects=0 tcpMs=-1 tlsMs=-1 headersMs=7000 bodyMs=-1 "
                + "elapsedMs=7000 httpCode=-1 ioFailure=HEADERS", onlyLog());
    }

    @Test public void unrelatedOrUntrustedPathsHaveNoObserver() {
        for (String path : new String[]{"pair", "applist", "actions/clipboard", "launch?private", "resume/private"})
            assertSame(EventListener.NONE, NvHTTP.StartupTiming.forPath(path));
    }

    // The application interceptor returns locally, before OkHttp's DNS and socket interceptors.
    private NvHTTP server(int code) throws IOException {
        NvHTTP http = new NvHTTP(new ComputerDetails.AddressTuple("192.0.2.1", 47989), 47984,
                "private-client", mock(X509Certificate.class), mock(LimelightCryptoProvider.class));
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(NvHTTP.LONG_CONNECTION_TIMEOUT, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(NvHTTP.READ_TIMEOUT, java.util.concurrent.TimeUnit.MILLISECONDS)
                .addInterceptor(chain -> {
            connects.add(chain.connectTimeoutMillis());
            reads.add(chain.readTimeoutMillis());
            Request request = chain.request();
            requests.add(request.url().scheme() + request.url().encodedPath());
            int status = request.isHttps() ? code : 200;
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(status).message("private-response")
                    .body(ResponseBody.create(xml, null)).build();
        }).build();
        ReflectionHelpers.setField(http, "httpClientLongConnectTimeout", client);
        return http;
    }

    @Test public void onlyRemoteAppListGetsExtraTcpTime() throws Exception {
        NvHTTP http = server(200);
        http.boundProductOperations();
        xml = "<root status_code=\"200\"><App><AppTitle>Desktop</AppTitle><ID>10</ID></App></root>";
        http.getAppList(false);
        assertEquals("Desktop", http.getAppList(true).getFirst().getAppName());
        http.getAppList();
        xml = "<root status_code=\"200\"><appversion>1</appversion></root>";
        http.getServerInfo(true);
        assertEquals(Arrays.asList(5000, 8000, 5000, 5000), connects);
        assertEquals(Arrays.asList(7000, 7000, 7000, 7000), reads);
        assertEquals(Arrays.asList("https/applist", "https/applist", "https/applist", "https/serverinfo"), requests);
    }

    @Test public void remoteAppListDoesNotRetryDenialOrSwitchToPlaintext() throws Exception {
        NvHTTP http = server(403);
        assertEquals(403, assertThrows(HostHttpResponseException.class, () -> http.getAppList(true)).getErrorCode());
        assertEquals(Arrays.asList("https/applist"), requests);
    }

    @Test public void knownPortUsesOneFreshHttpsRequestAndTimingIsOptIn() throws Exception {
        NvHTTP http = server(200);
        http.getServerInfo(true);
        assertTrue(ShadowLog.getLogsForTag("HubStartup").isEmpty());
        http.enableStartupTiming();
        http.getServerInfo(true);
        assertTrue(onlyLog().startsWith("event=media-http route=serverinfo "));
        assertEquals(Arrays.asList("https/serverinfo", "https/serverinfo"), requests);
    }

    @Test public void retains401PairingFallbackButPropagates403AndRedacts404() throws Exception {
        NvHTTP rejected = server(403);
        rejected.enableStartupTiming();
        assertEquals(403, assertThrows(HostHttpResponseException.class, () -> rejected.getServerInfo(true)).getErrorCode());
        NvHTTP missing = server(404);
        assertEquals("HTTP 404 (serverinfo)", assertThrows(FileNotFoundException.class, () -> missing.getServerInfo(true)).getMessage());
        NvHTTP unpaired = server(401);
        unpaired.enableStartupTiming();
        unpaired.getServerInfo(true);
        assertEquals(Arrays.asList("https/serverinfo", "https/serverinfo", "https/serverinfo", "http/serverinfo"), requests);
    }

    @Test public void missingIdentityAndXmlDenialRemainDistinctFromTransportErrors() throws Exception {
        NvHTTP http = server(200);
        http.enableStartupTiming();
        String info = http.getServerInfo(true);
        assertThrows(XmlPullParserException.class, () -> http.getComputerDetails(info));
        xml = "<root status_code=\"403\" status_message=\"private-reason\"/>";
        assertEquals(403, assertThrows(HostHttpResponseException.class, () -> http.getServerInfo(true)).getErrorCode());
        assertEquals(Arrays.asList("https/serverinfo", "https/serverinfo"), requests);
        for (ShadowLog.LogItem log : ShadowLog.getLogsForTag("HubStartup")) assertFalse(log.msg.contains("private"));
    }
}
