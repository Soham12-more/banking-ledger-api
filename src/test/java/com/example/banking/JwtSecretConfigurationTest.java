package com.example.banking;

import com.example.banking.security.JwtProperties;
import com.example.banking.security.JwtService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Plain unit tests -- no Spring context, no database. These are about the signing key's
 * configuration contract, which is decided in a constructor.
 */
class JwtSecretConfigurationTest {

    /**
     * A short secret must stop the application at startup, not at the first login.
     *
     * jjwt would reject an undersized HS256 key when it tried to sign, which turns a
     * configuration mistake into a 500 on the one endpoint that has to work for anyone to
     * use the system at all -- and only once real traffic arrives.
     */
    @Test
    @DisplayName("A secret shorter than 256 bits fails fast at construction")
    void shortSecretIsRejectedAtStartup() {
        JwtProperties tooShort = new JwtProperties("only-23-bytes-long-xxxx", Duration.ofMinutes(15), "banking-api");

        assertThatThrownBy(() -> new JwtService(tooShort))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }

    @Test
    @DisplayName("A 32-byte secret is accepted")
    void adequateSecretIsAccepted() {
        JwtProperties adequate = new JwtProperties(
                "exactly-thirty-two-bytes-of-key!", Duration.ofMinutes(15), "banking-api");

        assertThat(new JwtService(adequate)).isNotNull();
    }

    /**
     * The signing secret must never be printable. Records and Lombok-style value objects
     * generate a toString that includes every field, so one {@code log.info("{}", props)}
     * would put the key in a log file that is probably shipped somewhere central.
     */
    @Test
    @DisplayName("JwtProperties never stringifies the secret")
    void secretIsNotExposedByToString() {
        String secret = "a-secret-that-must-not-appear-in-logs!";
        JwtProperties properties = new JwtProperties(secret, Duration.ofMinutes(15), "banking-api");

        assertThat(properties.toString())
                .doesNotContain(secret)
                .contains("<redacted>");
    }
}
