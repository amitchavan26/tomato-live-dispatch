package com.example.tomato.payment;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class WebhookSignatureVerifier {

    private static final Pattern SIGNATURE_PATTERN =
            Pattern.compile("^t=(\\d+),v1=([0-9a-fA-F]{64})$");

    private final byte[] secretBytes;
    private final long toleranceSeconds;
    private final Clock clock;

    @Autowired
    public WebhookSignatureVerifier(
            @Value("${webhook.secret}") String secret,
            @Value("${webhook.timestamp-tolerance-seconds:300}") long toleranceSeconds) {
        this(secret, toleranceSeconds, Clock.systemUTC());
    }

    public WebhookSignatureVerifier(String secret, long toleranceSeconds, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must not be blank");
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
        this.clock = clock;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new BadCredentialsException("Missing X-Signature header");
        }

        Matcher matcher = SIGNATURE_PATTERN.matcher(signatureHeader.trim());
        if (!matcher.matches()) {
            throw new BadCredentialsException("Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            throw new BadCredentialsException("Invalid signature timestamp");
        }

        long nowSeconds = clock.instant().getEpochSecond();
        if (Math.abs(nowSeconds - timestamp) > toleranceSeconds) {
            throw new BadCredentialsException("Webhook timestamp outside allowed tolerance");
        }

        byte[] providedSig = HexFormat.of().parseHex(matcher.group(2));
        byte[] expectedSig = computeHmacSha256(timestamp, rawBody);

        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new BadCredentialsException("Invalid webhook signature");
        }
    }

    public byte[] computeHmacSha256(long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return mac.doFinal();
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}
