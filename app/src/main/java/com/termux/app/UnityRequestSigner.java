package com.termux.app;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs device requests to the UDM server with the per-device secret, so the secret itself is never sent.
 * Same scheme as DeviceRequestSigner.kt in the DPC and deviceSignature.ts on the server:
 * HMAC-SHA256 over "deviceId:METHOD:path:timestampMs:bodyHash", where bodyHash is "0" without a body.
 */
final class UnityRequestSigner {

    static final String HEADER_DEVICE_ID = "x-device-id";
    static final String HEADER_TIMESTAMP = "x-device-timestamp";
    static final String HEADER_SIGNATURE = "x-device-signature";

    private UnityRequestSigner() {}

    /** Returns the lowercase hex signature of a GET request. {@code path} excludes the query string. */
    static String signGet(String deviceId, String secretHex, String path, long timestampMs) throws Exception {
        String canonical = deviceId + ":GET:" + path + ":" + timestampMs + ":0";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hexToBytes(secretHex), "HmacSHA256"));
        StringBuilder hex = new StringBuilder();
        for (byte b : mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))) {
            hex.append(String.format(Locale.US, "%02x", b));
        }
        return hex.toString();
    }

    private static byte[] hexToBytes(String hex) {
        if (hex.length() % 2 != 0) throw new IllegalArgumentException("Device secret must be valid hex");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

}
