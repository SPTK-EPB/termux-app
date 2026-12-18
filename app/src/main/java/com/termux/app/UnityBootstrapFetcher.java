package com.termux.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads the UDM bootstrap script completely before anything runs it, and retries what can heal.
 * Every attempt is signed anew, since the server rejects an old timestamp.
 */
final class UnityBootstrapFetcher {

    /** Waits between attempts, about 10 minutes in total: long enough for Wi-Fi, NTP or a server restart. */
    static final long[] RETRY_DELAYS_MS = {5_000, 10_000, 20_000, 40_000, 80_000, 160_000, 300_000};

    private static final long MAX_DELAY_MS = 300_000;
    private static final int TIMEOUT_MS = 30_000;

    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    interface Log {
        void info(String message);
    }

    /** A response that another attempt cannot fix. */
    static final class PermanentFailureException extends IOException {
        PermanentFailureException(String message) {
            super(message);
        }
    }

    private static final class RetryableStatusException extends IOException {
        final long retryAfterMs;

        RetryableStatusException(int status, long retryAfterMs) {
            super("HTTP " + status);
            this.retryAfterMs = retryAfterMs;
        }
    }

    private final URL url;
    private final String deviceId;
    private final String deviceSecret;
    private final Sleeper sleeper;
    private final Log log;

    UnityBootstrapFetcher(String url, String deviceId, String deviceSecret, Sleeper sleeper, Log log) throws IOException {
        this.url = new URL(url);
        this.deviceId = deviceId;
        this.deviceSecret = deviceSecret;
        this.sleeper = sleeper;
        this.log = log;
    }

    /** Returns the complete script, or throws once the failure is permanent or the attempts are used up. */
    byte[] fetch() throws Exception {
        int attempts = RETRY_DELAYS_MS.length + 1;
        for (int attempt = 1; ; attempt++) {
            try {
                return fetchOnce();
            } catch (PermanentFailureException e) {
                throw e;
            } catch (IOException e) {
                String failure = "Bootstrap download attempt " + attempt + "/" + attempts + " failed: " + e;
                if (attempt == attempts) throw new IOException(failure, e);

                long delay = RETRY_DELAYS_MS[attempt - 1];
                if (e instanceof RetryableStatusException)
                    delay = Math.max(delay, ((RetryableStatusException) e).retryAfterMs);
                // Spread phones that share one client IP, which is what the server rate-limits.
                delay = Math.min(delay, MAX_DELAY_MS);
                delay += (long) (Math.random() * delay / 4);
                log.info(failure + ". Retrying in " + delay / 1000 + "s.");
                sleeper.sleep(delay);
            }
        }
    }

    private byte[] fetchOnce() throws Exception {
        long timestamp = System.currentTimeMillis();
        String signature = UnityRequestSigner.signGet(deviceId, deviceSecret, url.getPath(), timestamp);

        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            // Transparent gzip would hide the Content-Length that readBody() checks.
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty(UnityRequestSigner.HEADER_DEVICE_ID, deviceId);
            connection.setRequestProperty(UnityRequestSigner.HEADER_TIMESTAMP, String.valueOf(timestamp));
            connection.setRequestProperty(UnityRequestSigner.HEADER_SIGNATURE, signature);

            int status = connection.getResponseCode();
            if (status == HttpURLConnection.HTTP_OK) return readBody(connection);
            // 401 includes "timestamp out of range": a new phone's clock may not be set yet.
            if (status == 401 || status == 408 || status == 429 || status >= 500)
                throw new RetryableStatusException(status, parseRetryAfterMs(connection.getHeaderField("Retry-After")));
            throw new PermanentFailureException("Bootstrap download rejected: HTTP " + status);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readBody(HttpURLConnection connection) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (InputStream in = connection.getInputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) body.write(buffer, 0, read);
        }
        // Not every HttpURLConnection implementation reports a connection that closed early.
        int expected = connection.getContentLength();
        if (expected >= 0 && body.size() != expected)
            throw new IOException("Incomplete body: " + body.size() + " of " + expected + " bytes");
        if (body.size() == 0) throw new IOException("Empty body");
        return body.toByteArray();
    }

    /** Only the seconds form, which is what the UDM server sends. */
    private static long parseRetryAfterMs(String value) {
        try {
            return value == null ? 0 : Math.max(0, Math.min(Long.parseLong(value.trim()), MAX_DELAY_MS / 1000)) * 1000;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

}
