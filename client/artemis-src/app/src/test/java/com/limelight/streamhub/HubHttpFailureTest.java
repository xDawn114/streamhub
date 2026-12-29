package com.limelight.streamhub;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, manifest=Config.NONE, application=android.app.Application.class)
public class HubHttpFailureTest {
    private static void readRequest(BufferedReader reader, String method) throws IOException {
        String path = method.equals("POST") ? "/v1/files/tasks" : "/v1/files/tasks/abcdefgh/data";
        assertEquals(method + " " + path + " HTTP/1.1", reader.readLine());
        String line;
        int bytes = 0;
        while (!(line = reader.readLine()).isEmpty()) {
            if (line.startsWith("Content-Length: ")) bytes = Integer.parseInt(line.substring(16));
        }
        assertEquals(method.equals("GET") ? 0 : method.equals("PUT") ? 1 : 2, bytes);
        for (int i = 0; i < bytes; i++) assertNotEquals(-1, reader.read());
    }

    private static IOException interruptFile(String method, int status) throws Exception {
        try (var endpoint = new HubAddressUpdateTest.Endpoint()) {
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            var server = endpoint.worker.submit(() -> {
                // A reused connection is where the HTTP stack can silently replay a write.
                try (var socket = endpoint.listener.accept()) {
                    socket.setSoTimeout(4000);
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    var output = socket.getOutputStream();
                    readRequest(reader, "GET");
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nA".getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                    readRequest(reader, method);
                    if (status != 0) {
                        output.write(("HTTP/1.1 " + status + " Fixture\r\nContent-Length: 12\r\n\r\nabc")
                                .getBytes(StandardCharsets.US_ASCII));
                        output.flush();
                    }
                }
                if (status == 0) {
                    endpoint.listener.setSoTimeout(1000);
                    try (var replay = endpoint.listener.accept()) {
                        fail("The file write was replayed before checking the remote offset");
                    } catch (SocketTimeoutException expected) { }
                }
                return null;
            });
            assertArrayEquals(new byte[]{65}, client.fileData("abcdefgh", 0, null, "test", "test"));
            IOException error = assertThrows(IOException.class, () -> {
                if (method.equals("POST")) client.fileJson("files/tasks", new JSONObject(), "test", "test");
                else client.fileData("abcdefgh", 1, method.equals("PUT") ? new byte[]{66} : null, "test", "test");
            });
            server.get(6, TimeUnit.SECONDS);
            return error;
        }
    }

    @Test public void truncatedDownloadAndUploadAckResumeOnlyKnownTasks() throws Exception {
        for (String method : new String[]{"GET", "PUT"}) {
            IOException error = interruptFile(method, 200);
            assertTrue(error.toString(), error instanceof EOFException);
            assertTrue(HubFileRetryPolicy.shouldRetry(error, 0, true));
            assertFalse(HubFileRetryPolicy.shouldRetry(error, 0, false));
        }
    }

    @Test public void lostHeadersNeverReplayAWriteInsideTheHttpClient() throws Exception {
        for (String method : new String[]{"PUT", "POST"}) {
            IOException error = interruptFile(method, 0);
            assertTrue(error.toString(), error instanceof EOFException);
            assertEquals(method.equals("PUT"), HubFileRetryPolicy.shouldRetry(error, 0, method.equals("PUT")));
        }
    }

    @Test public void truncatedDenialAndConflictStillBlockRetries() throws Exception {
        for (int status : new int[]{403, 409}) {
            IOException error = interruptFile("PUT", status);
            assertTrue(error.toString(), error instanceof HubFileRetryPolicy.HttpFailure);
            assertEquals(status, ((HubFileRetryPolicy.HttpFailure) error).status);
            assertFalse(HubFileRetryPolicy.shouldRetry(error, 0, true));
        }
    }

    @Test public void statusSurvivesEmptyOrNonJsonErrorBodies() {
        for (String body : new String[]{"", "<html>unavailable</html>"}) {
            HubFileRetryPolicy.HttpFailure busy = HubControlClient.httpFailure(503, body, "请求失败");
            assertEquals(503, busy.status);
            assertTrue(HubFileRetryPolicy.shouldRetry(busy, 0, true));
            HubFileRetryPolicy.HttpFailure denied = HubControlClient.httpFailure(403, body, "请求失败");
            assertEquals(403, denied.status);
            assertFalse(HubFileRetryPolicy.shouldRetry(denied, 0, true));
        }
    }

    @Test public void reselectRequiresAnExplicitBooleanConflict() {
        assertFalse(HubControlClient.httpFailure(409, "{\"reselect\":\"true\"}", "请求失败").reselect);
        assertFalse(HubControlClient.httpFailure(503, "{\"reselect\":true}", "请求失败").reselect);
        assertFalse(HubControlClient.httpFailure(409, "重新选择", "请求失败").reselect);
    }

    @Test public void structuredServerMessageRemainsAvailable() {
        assertEquals("permission denied", HubControlClient.httpFailure(403,
                "{\"message\":\"permission denied\"}", "请求失败").getMessage());
    }
}
