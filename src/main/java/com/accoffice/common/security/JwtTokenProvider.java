package com.accoffice.common.security;

import com.accoffice.auth.model.User;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.UUID;

@Component
public class JwtTokenProvider {
    private final SecretKey secretKey;
    private final long expirationMs;
    private final JdbcClient db;

    public JwtTokenProvider(@Value("${app.jwt.secret}") String secret,
                            @Value("${app.jwt.expiration-ms}") long expirationMs, JdbcClient db) {
        this.secretKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
        this.db = db;
    }

    public String generateToken(User user) {
        UUID id = UUID.randomUUID();
        OffsetDateTime expiry = OffsetDateTime.now().plus(java.time.Duration.ofMillis(expirationMs));
        db.sql("DELETE FROM auth_sessions WHERE expires_at <= now()").update();
        db.sql("INSERT INTO auth_sessions(id, user_id, expires_at) VALUES (?, ?, ?)")
                .params(id, user.getId(), expiry).update();
        return Jwts.builder().subject(user.getId().toString()).id(id.toString())
                .issuedAt(new Date()).expiration(Date.from(expiry.toInstant()))
                .signWith(secretKey).compact();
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
}
