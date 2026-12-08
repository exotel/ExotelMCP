package com.example.mcp_api.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * VO-6436: the owner id stored in sms_callbacks.user_id: HMAC-SHA256 of the caller's API token, keyed by a server
 * secret (exotel.callbacks.hash-key / CALLBACK_HASH_KEY). It replaces an unsalted MD5 of the token, which anyone
 * with the table could test guesses against. The send path (write) and exotel_sms_get_delivery_status (lookup)
 * both use {@link #hash}. Rows written with the old MD5 no longer match and age out via {@code SmsCallbackRetention}.
 */
@Component
public class CallbackOwnerHash {

    private static final Logger logger = LoggerFactory.getLogger(CallbackOwnerHash.class);
    private static final String ALGORITHM = "HmacSHA256";
    static final int MIN_KEY_BYTES = 32;

    private final SecretKeySpec key;

    @Autowired
    public CallbackOwnerHash(@Value("${exotel.callbacks.hash-key:}") String configuredKey) {
        if (configuredKey == null || configuredKey.isBlank()) {
            this.key = randomKey();
            logger.warn("exotel.callbacks.hash-key (CALLBACK_HASH_KEY) is not set: using a random key for this process. "
                    + "exotel_sms_get_delivery_status will not find messages sent before a restart or through another instance.");
        } else {
            byte[] bytes = configuredKey.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < MIN_KEY_BYTES) {
                logger.warn("exotel.callbacks.hash-key (CALLBACK_HASH_KEY) is shorter than {} bytes; use a longer random value",
                        MIN_KEY_BYTES);
            }
            this.key = new SecretKeySpec(bytes, ALGORITHM);
        }
    }

    private CallbackOwnerHash(SecretKeySpec key) {
        this.key = key;
    }

    /** A hasher with a fresh random key and no startup warning; for objects built outside Spring (tests). */
    static CallbackOwnerHash withRandomKey() {
        return new CallbackOwnerHash(randomKey());
    }

    private static SecretKeySpec randomKey() {
        byte[] bytes = new byte[MIN_KEY_BYTES];
        new SecureRandom().nextBytes(bytes);
        return new SecretKeySpec(bytes, ALGORITHM);
    }

    /** Lower-case hex HMAC-SHA256 of the token (64 chars). A null token hashes as the empty string. */
    public String hash(String token) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal((token == null ? "" : token).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
