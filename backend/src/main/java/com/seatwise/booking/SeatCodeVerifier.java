package com.seatwise.booking;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SeatCodeVerifier {

    private final String secret;

    public SeatCodeVerifier(@Value("${seatwise.booking.seat-code-secret:}") String secret) {
        this.secret = secret;
    }

    public String issue(long bookingId, long seatId, Instant expiresAt) {
        requireStrongSecret();
        String payload = bookingId + ":" + seatId + ":" + expiresAt.getEpochSecond();
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return encodedPayload + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sign(encodedPayload));
    }

    public boolean isValid(String token, long bookingId, long seatId, Instant now) {
        if (secret.length() < 32 || token == null) {
            return false;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 2 || !MessageDigest.isEqual(sign(parts[0]), decode(parts[1]))) {
            return false;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String[] values = payload.split(":", -1);
            return values.length == 3
                    && Long.parseLong(values[0]) == bookingId
                    && Long.parseLong(values[1]) == seatId
                    && Long.parseLong(values[2]) >= now.getEpochSecond();
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private byte[] sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", exception);
        }
    }

    private void requireStrongSecret() {
        if (secret.length() < 32) {
            throw new IllegalStateException("SEATWISE_SEAT_CODE_SECRET must contain at least 32 characters");
        }
    }

    private static byte[] decode(String signature) {
        try {
            return Base64.getUrlDecoder().decode(signature);
        } catch (IllegalArgumentException exception) {
            return new byte[0];
        }
    }
}
