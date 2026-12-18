package com.seatwise.device;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 签到设备区域二维码令牌：短时 TTL、带随机 nonce、独立类型前缀与 HMAC-SHA256 签名。
 *
 * <p>格式为 {@code SWQR1.<base64url(payload)>.<base64url(signature)>}，payload 为
 * {@code 1:<zoneId>:<issuedEpoch>:<expiresEpoch>:<nonce>}。令牌在同一区域有效期内可被多名学生重复扫描。
 */
@Component
public class DeviceQrTokenService {

    public enum Verification {
        VALID,
        INVALID,
        EXPIRED,
        ZONE_MISMATCH
    }

    public record IssuedToken(String token, Instant issuedAt, Instant expiresAt, long ttlSeconds) {
    }

    static final String TOKEN_PREFIX = "SWQR1";
    private static final String PAYLOAD_VERSION = "1";
    private static final long MAX_TTL_SECONDS = 300;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String secret;
    private final long ttlSeconds;
    private final Clock clock;

    @Autowired
    public DeviceQrTokenService(
            @Value("${seatwise.device.qr-secret:}") String secret,
            @Value("${seatwise.device.qr-ttl-seconds:60}") long ttlSeconds,
            ObjectProvider<Clock> clockProvider) {
        this(secret, ttlSeconds, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    DeviceQrTokenService(String secret, long ttlSeconds, Clock clock) {
        if (ttlSeconds <= 0 || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalStateException(
                    "seatwise.device.qr-ttl-seconds must be between 1 and " + MAX_TTL_SECONDS);
        }
        this.secret = secret;
        this.ttlSeconds = ttlSeconds;
        this.clock = clock;
    }

    public IssuedToken issue(String zoneId) {
        requireStrongSecret();
        if (zoneId == null || zoneId.isBlank() || zoneId.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Device zone is invalid");
        }
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plusSeconds(ttlSeconds);
        byte[] nonceBytes = new byte[16];
        RANDOM.nextBytes(nonceBytes);
        String nonce = encode(nonceBytes);
        String payload = PAYLOAD_VERSION + ':' + zoneId + ':'
                + issuedAt.getEpochSecond() + ':' + expiresAt.getEpochSecond() + ':' + nonce;
        String encodedPayload = encode(payload.getBytes(StandardCharsets.UTF_8));
        String signingInput = TOKEN_PREFIX + '.' + encodedPayload;
        String token = signingInput + '.' + encode(sign(signingInput));
        return new IssuedToken(token, issuedAt, expiresAt, ttlSeconds);
    }

    public Verification verify(String token, String expectedZoneId, Instant now) {
        requireStrongSecret();
        if (token == null || token.isEmpty() || token.length() > 512
                || expectedZoneId == null || expectedZoneId.isBlank() || now == null) {
            return Verification.INVALID;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !TOKEN_PREFIX.equals(parts[0])) {
            return Verification.INVALID;
        }
        try {
            byte[] expectedSignature = sign(parts[0] + '.' + parts[1]);
            byte[] providedSignature = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSignature, providedSignature)) {
                return Verification.INVALID;
            }
            String payload = new String(
                    Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            String[] fields = payload.split(":", -1);
            if (fields.length != 5 || !PAYLOAD_VERSION.equals(fields[0])
                    || fields[1].isBlank() || fields[4].isBlank() || fields[4].length() > 64) {
                return Verification.INVALID;
            }
            long issuedEpoch = Long.parseLong(fields[2]);
            long expiresEpoch = Long.parseLong(fields[3]);
            if (expiresEpoch <= issuedEpoch || expiresEpoch - issuedEpoch > MAX_TTL_SECONDS) {
                return Verification.INVALID;
            }
            if (now.getEpochSecond() >= expiresEpoch) {
                return Verification.EXPIRED;
            }
            if (!MessageDigest.isEqual(
                    fields[1].getBytes(StandardCharsets.UTF_8),
                    expectedZoneId.getBytes(StandardCharsets.UTF_8))) {
                return Verification.ZONE_MISMATCH;
            }
            return Verification.VALID;
        } catch (IllegalArgumentException ex) {
            return Verification.INVALID;
        }
    }

    private byte[] sign(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign device QR token", ex);
        }
    }

    private void requireStrongSecret() {
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException(
                    "SEATWISE_DEVICE_QR_SECRET must contain at least 32 characters");
        }
    }

    private static String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
