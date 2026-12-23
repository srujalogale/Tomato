package com.tomato.payment;

import com.tomato.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Verifies X-Signature header: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 */
@Component
public class WebhookSignatureVerifier {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] secretBytes;
    private final long maxAgeSeconds;

    public WebhookSignatureVerifier(
            @Value("${app.webhook.secret}") String secret,
            @Value("${app.webhook.max-age-seconds:300}") long maxAgeSeconds
    ) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("WEBHOOK_SECRET must be set");
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.maxAgeSeconds = maxAgeSeconds;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw invalidSignature("Missing X-Signature header");
        }
        if (rawBody == null) {
            throw invalidSignature("Missing request body");
        }

        String timestampPart = null;
        String signaturePart = null;
        for (String token : signatureHeader.split(",")) {
            String trimmed = token.trim();
            if (trimmed.startsWith("t=")) {
                timestampPart = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                signaturePart = trimmed.substring(3).trim();
            }
        }

        if (timestampPart == null || signaturePart == null || signaturePart.isEmpty()) {
            throw invalidSignature("Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampPart);
        } catch (NumberFormatException ex) {
            throw invalidSignature("Invalid timestamp in X-Signature header");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > maxAgeSeconds) {
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "TIMESTAMP_EXPIRED",
                    "Webhook timestamp is outside the allowed 5-minute window"
            );
        }

        byte[] expectedHex = computeSignatureHex(timestamp, rawBody).getBytes(StandardCharsets.UTF_8);
        byte[] providedHex = signaturePart.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedHex, providedHex)) {
            throw invalidSignature("Invalid webhook signature");
        }
    }

    private String computeSignatureHex(long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secretBytes, HMAC_SHA256));
            mac.update(String.valueOf(timestamp).getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return HEX.formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    private ApiException invalidSignature(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", message);
    }
}
