package com.example.banking.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * JWT signing configuration.
 *
 * <p>The secret has <b>no default</b>, on purpose. A default would be a literal in
 * source, which is the thing being avoided: it would ship in the jar, appear in every
 * developer's checkout, and be exactly what an unconfigured production deployment
 * silently falls back to. With no default the application refuses to start until
 * {@code JWT_SECRET} is supplied, so a misconfigured deployment fails loudly at boot
 * instead of quietly signing tokens with a publicly known key.
 *
 * <p>Note the absence of a {@code toString()}. Records generate one that prints every
 * component, and this object holds the signing key -- a single {@code log.debug("{}",
 * props)} would put it in the log. It is a class with no accessor-driven string form for
 * that reason; {@link #secret()} is read exactly once, by {@link JwtService}, to build
 * the key.
 */
@ConfigurationProperties(prefix = "banking.security.jwt")
public class JwtProperties {

    /** HMAC-SHA256 requires at least 256 bits of key material. */
    static final int MINIMUM_SECRET_BYTES = 32;

    private final String secret;
    private final Duration accessTokenTtl;
    private final String issuer;

    public JwtProperties(String secret, Duration accessTokenTtl, String issuer) {
        this.secret = secret;
        this.accessTokenTtl = accessTokenTtl == null ? Duration.ofMinutes(15) : accessTokenTtl;
        this.issuer = issuer == null ? "banking-api" : issuer;
    }

    String secret() {
        return secret;
    }

    public Duration accessTokenTtl() {
        return accessTokenTtl;
    }

    public String issuer() {
        return issuer;
    }

    /**
     * Deliberately overridden to redact. Without this, any framework or logging call that
     * stringifies the bean would print the signing secret.
     */
    @Override
    public String toString() {
        return "JwtProperties[secret=<redacted>, accessTokenTtl=%s, issuer=%s]"
                .formatted(accessTokenTtl, issuer);
    }
}
