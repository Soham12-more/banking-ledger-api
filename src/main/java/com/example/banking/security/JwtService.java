package com.example.banking.security;

import com.example.banking.domain.Customer;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and verifies HS256 access tokens.
 *
 * <p>The token carries the customer's {@code external_id} as its subject, never the
 * numeric primary key. Surrogate keys are sequential, so putting one in a token that
 * clients can decode (a JWT payload is base64, not encrypted) would hand out a rough
 * count of how many customers the bank has and let anyone enumerate neighbours.
 *
 * <p>The role is carried as a claim for convenience, but it is <b>not</b> trusted for
 * authorization on its own -- {@link JwtAuthenticationFilter} re-reads the customer from
 * the database and builds authorities from the stored role. A claim is a snapshot of the
 * moment the token was issued; a role changed since then must take effect immediately,
 * not whenever the token happens to expire.
 */
@Service
public class JwtService {

    private final SecretKey signingKey;
    private final Duration accessTokenTtl;
    private final String issuer;

    public JwtService(JwtProperties properties) {
        byte[] keyBytes = properties.secret().getBytes(StandardCharsets.UTF_8);

        // Fail at startup, not at the first login. jjwt would reject a short key when it
        // tried to sign, turning a configuration mistake into a runtime 500 on an
        // endpoint that is meant to always work.
        if (keyBytes.length < JwtProperties.MINIMUM_SECRET_BYTES) {
            throw new IllegalStateException(
                    "banking.security.jwt.secret must be at least %d bytes for HS256; got %d"
                            .formatted(JwtProperties.MINIMUM_SECRET_BYTES, keyBytes.length));
        }

        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.accessTokenTtl = properties.accessTokenTtl();
        this.issuer = properties.issuer();
    }

    public IssuedToken issue(Customer customer, Instant now) {
        Instant expiresAt = now.plus(accessTokenTtl);

        String token = Jwts.builder()
                .issuer(issuer)
                .subject(customer.getExternalId().toString())
                .claim("role", customer.getRole().name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();

        return new IssuedToken(token, expiresAt, accessTokenTtl);
    }

    /**
     * Verifies signature, issuer and expiry, and extracts the subject.
     *
     * Returns empty rather than throwing for ANY invalid token -- bad signature, expired,
     * malformed, wrong issuer, unparseable subject. The caller turns all of those into
     * one identical 401. Distinguishing them in the response would tell an attacker
     * which part of a forged token to fix next.
     *
     * <p>{@code parseSignedClaims} rejects unsigned tokens outright, which is what closes
     * the {@code alg: none} attack: a token whose header claims no algorithm never
     * reaches the claim-reading code.
     */
    public Optional<UUID> verifyAndExtractSubject(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            return Optional.of(UUID.fromString(claims.getSubject()));
        } catch (JwtException | IllegalArgumentException invalid) {
            // Deliberately not logged at anything above debug and never with the token
            // itself: a token in a log file is a credential in a log file.
            return Optional.empty();
        }
    }

    public record IssuedToken(String token, Instant expiresAt, Duration ttl) {
    }
}
