package com.termux.app;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class UnityBootstrapFetcherTest {

    private static final String PATH = "/api/provisioning/termux/bootstrap";
    private static final String SCRIPT = "echo one\necho two\n";
    private static final String OK = response("200 OK", "", SCRIPT);

    private ServerSocket server;
    private final List<Map<String, String>> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> sleeps = new ArrayList<>();

    @Before
    public void openServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    }

    @After
    public void closeServer() throws IOException {
        server.close();
    }

    private static String response(String status, String headers, String body) {
        return "HTTP/1.1 " + status + "\r\nContent-Length: " + body.length() + "\r\nConnection: close\r\n"
            + headers + "\r\n" + body;
    }

    /** Answers each connection with the next raw response, and the last one from then on. */
    private void serve(String... responses) {
        Thread thread = new Thread(() -> {
            for (int i = 0; ; i++) {
                try (Socket socket = server.accept()) {
                    BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    Map<String, String> request = new HashMap<>();
                    request.put("", in.readLine());
                    for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                        int colon = line.indexOf(':');
                        request.put(line.substring(0, colon).toLowerCase(Locale.US), line.substring(colon + 1).trim());
                    }
                    requests.add(request);
                    String response = responses[Math.min(i, responses.length - 1)];
                    socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                } catch (IOException e) {
                    if (server.isClosed()) return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private String fetch() throws Exception {
        byte[] script = new UnityBootstrapFetcher("http://127.0.0.1:" + server.getLocalPort() + PATH, "dev-a", "00ff",
            ms -> {
                sleeps.add(ms);
                Thread.sleep(2); // So that the next attempt gets another timestamp
            }, message -> {}).fetch();
        return new String(script, StandardCharsets.US_ASCII);
    }

    @Test
    public void returnsTheScriptWithoutRetrying() throws Exception {
        serve(OK);
        Assert.assertEquals(SCRIPT, fetch());
        Assert.assertEquals(1, requests.size());
        Assert.assertEquals("GET " + PATH + " HTTP/1.1", requests.get(0).get(""));
    }

    @Test
    public void signsEveryAttemptAnew() throws Exception {
        serve(response("503 Service Unavailable", "", "down"), OK);
        Assert.assertEquals(SCRIPT, fetch());
        Assert.assertEquals(2, requests.size());
        for (Map<String, String> request : requests) {
            Assert.assertEquals("dev-a", request.get(UnityRequestSigner.HEADER_DEVICE_ID));
            long timestamp = Long.parseLong(request.get(UnityRequestSigner.HEADER_TIMESTAMP));
            Assert.assertEquals(UnityRequestSigner.signGet("dev-a", "00ff", PATH, timestamp),
                request.get(UnityRequestSigner.HEADER_SIGNATURE));
        }
        Assert.assertNotEquals(requests.get(0).get(UnityRequestSigner.HEADER_TIMESTAMP),
            requests.get(1).get(UnityRequestSigner.HEADER_TIMESTAMP));
    }

    @Test
    public void waitsAtLeastRetryAfterOn429() throws Exception {
        serve(response("429 Too Many Requests", "Retry-After: 42\r\n", "# Error: rate limit exceeded\nexit 1\n"), OK);
        Assert.assertEquals(SCRIPT, fetch());
        Assert.assertEquals(1, sleeps.size());
        Assert.assertTrue("slept " + sleeps, sleeps.get(0) >= 42_000 && sleeps.get(0) <= 52_500);
    }

    @Test
    public void retriesA401BecauseTheClockMayBeWrong() throws Exception {
        serve(response("401 Unauthorized", "", "exit 1\n"), OK);
        Assert.assertEquals(SCRIPT, fetch());
    }

    @Test
    public void neverReturnsATruncatedScript() throws Exception {
        serve("HTTP/1.1 200 OK\r\nContent-Length: 500\r\nConnection: close\r\n\r\necho one\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n40\r\necho one\n", OK);
        Assert.assertEquals(SCRIPT, fetch());
        Assert.assertEquals(3, requests.size());
    }

    @Test
    public void retriesAnEmptyScriptAndADroppedConnection() throws Exception {
        serve(response("200 OK", "", ""), "", OK);
        Assert.assertEquals(SCRIPT, fetch());
    }

    @Test
    public void stopsAtOnceOnAPermanentError() throws Exception {
        for (String status : new String[]{"403 Forbidden", "404 Not Found", "302 Found"}) {
            server.close();
            openServer();
            requests.clear();
            serve(response(status, "Location: http://127.0.0.1:1/\r\n", "exit 1\n"));
            Assert.assertThrows(status, UnityBootstrapFetcher.PermanentFailureException.class, this::fetch);
            Assert.assertEquals(1, requests.size());
        }
        Assert.assertTrue(sleeps.isEmpty());
    }

    @Test
    public void givesUpAfterTheLastAttempt() throws Exception {
        serve(response("500 Internal Server Error", "", "exit 1\n"));
        IOException e = Assert.assertThrows(IOException.class, this::fetch);
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("8/8") && e.getMessage().contains("HTTP 500"));
        Assert.assertEquals(8, requests.size());
        Assert.assertEquals(UnityBootstrapFetcher.RETRY_DELAYS_MS.length, sleeps.size());
    }

}
