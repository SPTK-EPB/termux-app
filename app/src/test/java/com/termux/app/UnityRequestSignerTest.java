package com.termux.app;

import org.junit.Assert;
import org.junit.Test;

public class UnityRequestSignerTest {

    /** Expected value computed with Python's hmac module, from the server's canonical string. */
    @Test
    public void signGet_matchesServerScheme() throws Exception {
        StringBuilder key = new StringBuilder();
        for (int i = 0; i < 2; i++) key.append("00112233445566778899aabbccddeeff");
        Assert.assertEquals(
            "8e6aa87588781e9ccf0c5bb716e0a9a81dbb8a58aa48348825281bfae7dcce7d",
            UnityRequestSigner.signGet("dev-a", key.toString(), "/api/provisioning/termux/bootstrap", 1700000000000L));
    }

    @Test(expected = IllegalArgumentException.class)
    public void signGet_rejectsOddLengthSecret() throws Exception {
        UnityRequestSigner.signGet("dev-a", "abc", "/p", 1L);
    }

}
