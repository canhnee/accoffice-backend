package com.accoffice.common.security;

import com.accoffice.auth.model.User;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.UUID;

@Component
public class JwtTokenProvider {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey secretKey;
    private final long expirationMs;
    private final long refreshExpirationMs;
    private final JdbcClient db;

    public record SessionTokens(String accessToken, String refreshToken) {}
    public record RefreshedSession(long userId, SessionTokens tokens) {}

    public JwtTokenProvider(@Value("${app.jwt.secret:}") String secret,
                            @Value("${app.jwt.expiration-ms}") long expirationMs,
                            @Value("${app.jwt.refresh-expiration-ms:604800000}") long refreshExpirationMs,
                            JdbcClient db,
                            Environment env) {
        byte[] keyBytes = secret == null ? new byte[0] : secret.strip().getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            boolean devOrTest = env.getProperty("DEV_LOGIN_ENABLED", Boolean.class, false)
                    || env.acceptsProfiles(Profiles.of("dev", "test"));
            if (!devOrTest) {
                throw new IllegalStateException("JWT_SECRET phải được cấu hình tối thiểu 32 byte khi chạy môi trường thật.");
            }
            keyBytes = new byte[32];
            RANDOM.nextBytes(keyBytes);
        }
        this.secretKey = Keys.hmacShaKeyFor(keyBytes);
        this.expirationMs = expirationMs;
        this.refreshExpirationMs = refreshExpirationMs;
        this.db = db;
    }

    public String generateToken(User user) {
        return generateSessionTokens(user).accessToken();
    }

    public SessionTokens generateSessionTokens(User user) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiry = now.plus(Duration.ofMillis(expirationMs));
        OffsetDateTime refreshExpiry = now.plus(Duration.ofMillis(refreshExpirationMs));
        String refreshToken = newRefreshToken();

        db.sql("DELETE FROM auth_sessions WHERE COALESCE(refresh_expires_at, expires_at) <= now()").update();
        db.sql("""
                INSERT INTO auth_sessions(id, user_id, expires_at, refresh_token_hash, refresh_expires_at)
                VALUES (?, ?, ?, ?, ?)
                """)
                .params(id, user.getId(), expiry, sha256Hex(refreshToken), refreshExpiry)
                .update();

        return new SessionTokens(buildJwt(user.getId(), id, expiry), refreshToken);
    }

    public RefreshedSession refreshSession(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Phiên làm việc đã hết hạn. Vui lòng đăng nhập lại.");
        }
        String hash = sha256Hex(rawRefreshToken.strip());
        var found = db.sql("""
                SELECT s.id, s.user_id
                FROM auth_sessions s
                JOIN users u ON u.id = s.user_id
                WHERE s.refresh_token_hash = ?
                  AND s.refresh_expires_at > now()
                  AND u.active
                FOR UPDATE OF s
                """)
                .param(hash)
                .query((rs, i) -> new SessionRow(rs.getObject(1, UUID.class), rs.getLong(2)))
                .optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "Phiên làm việc đã hết hạn. Vui lòng đăng nhập lại."));

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiry = now.plus(Duration.ofMillis(expirationMs));
        OffsetDateTime refreshExpiry = now.plus(Duration.ofMillis(refreshExpirationMs));
        String nextRefreshToken = newRefreshToken();

        int updated = db.sql("""
                UPDATE auth_sessions
                SET expires_at = ?, refresh_token_hash = ?, refresh_expires_at = ?
                WHERE id = ? AND refresh_token_hash = ?
                """)
                .params(expiry, sha256Hex(nextRefreshToken), refreshExpiry, found.sessionId(), hash)
                .update();
        if (updated == 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Phiên làm việc đã hết hạn. Vui lòng đăng nhập lại.");
        }

        return new RefreshedSession(
                found.userId(),
                new SessionTokens(buildJwt(found.userId(), found.sessionId(), expiry), nextRefreshToken)
        );
    }

    public UserPrincipal parseToken(String token) {
        var claims = Jwts.parser().verifyWith(secretKey).build().parseSignedClaims(token).getPayload();
        if (claims.getId() == null) throw new IllegalArgumentException("Missing session");
        UUID id = UUID.fromString(claims.getId());
        long userId = Long.parseLong(claims.getSubject());
        return db.sql("""
                SELECT u.username, u.role FROM auth_sessions s JOIN users u ON u.id = s.user_id
                WHERE s.id = ? AND s.user_id = ? AND s.expires_at > now() AND u.active
                """).params(id, userId)
                .query((rs, i) -> new UserPrincipal(userId, rs.getString(1), rs.getString(2), true, id))
                .optional().orElseThrow(() -> new IllegalArgumentException("Expired session"));
    }

    public void revokeAll(long userId) {
        db.sql("DELETE FROM auth_sessions WHERE user_id = ?").param(userId).update();
    }

    public void revoke(UserPrincipal user) {
        db.sql("DELETE FROM auth_sessions WHERE id = ? AND user_id = ?")
                .params(user.sessionId(), user.id()).update();
    }

    private String buildJwt(long userId, UUID sessionId, OffsetDateTime expiry) {
        return Jwts.builder()
                .subject(Long.toString(userId))
                .id(sessionId.toString())
                .issuedAt(new Date())
                .expiration(Date.from(expiry.toInstant()))
                .signWith(secretKey)
                .compact();
    }

    private static String newRefreshToken() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private record SessionRow(UUID sessionId, long userId) {}
}
