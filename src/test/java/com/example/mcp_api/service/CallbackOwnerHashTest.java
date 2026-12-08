package com.example.mcp_api.service;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436: sms_callbacks owner id is a keyed HMAC-SHA256 of the token, not an unsalted MD5. */
class CallbackOwnerHashTest {

    private static final String KEY = "callback-hash-test-key-0123456789abcdef";

    @Test
    void isHmacSha256OfTheTokenUnderTheConfiguredKey() throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = HexFormat.of().formatHex(mac.doFinal("tok".getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, new CallbackOwnerHash(KEY).hash("tok"));
        assertEquals(64, expected.length());
    }

    @Test
    void sameKeyIsStableAcrossInstancesSoLookupsMatchWrites() {
        assertEquals(new CallbackOwnerHash(KEY).hash("tok"), new CallbackOwnerHash(KEY).hash("tok"));
        assertNotEquals(new CallbackOwnerHash(KEY).hash("tok"), new CallbackOwnerHash(KEY).hash("tok2"));
    }

    @Test
    void differentKeysGiveDifferentIdsAndNotTheOldMd5() throws Exception {
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest("tok".getBytes(StandardCharsets.UTF_8)));
        String a = new CallbackOwnerHash(KEY).hash("tok");
        assertNotEquals(a, new CallbackOwnerHash(KEY + "x").hash("tok"));
        assertNotEquals(md5, a);
    }

    @Test
    void unsetKeyUsesARandomKeyPerInstance() {
        CallbackOwnerHash one = new CallbackOwnerHash("");
        CallbackOwnerHash two = new CallbackOwnerHash(null);
        assertEquals(one.hash("tok"), one.hash("tok"));
        assertNotEquals(one.hash("tok"), two.hash("tok"));
        assertNotEquals(CallbackOwnerHash.withRandomKey().hash("tok"), CallbackOwnerHash.withRandomKey().hash("tok"));
    }

    @Test
    void nullTokenHashesLikeEmpty() {
        CallbackOwnerHash h = new CallbackOwnerHash(KEY);
        assertEquals(h.hash(""), h.hash(null));
    }
}
