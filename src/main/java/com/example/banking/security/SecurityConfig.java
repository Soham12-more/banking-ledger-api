package com.example.banking.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
// Turns on @PreAuthorize. Without it the annotations parse fine and are silently ignored,
// which is the worst possible failure mode: every endpoint looks guarded and none is.
// AuthorizationTest exists partly to make that mistake impossible to ship unnoticed.
@EnableMethodSecurity
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final ProblemAuthenticationEntryPoint authenticationEntryPoint;
    private final ProblemAccessDeniedHandler accessDeniedHandler;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                          ProblemAuthenticationEntryPoint authenticationEntryPoint,
                          ProblemAccessDeniedHandler accessDeniedHandler) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.accessDeniedHandler = accessDeniedHandler;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        return http
                /*
                 * CSRF disabled -- correct HERE, and only because of how this API
                 * authenticates.
                 *
                 * CSRF works because the browser attaches AMBIENT credentials to a
                 * cross-site request automatically: cookies go out with a form POST from
                 * evil.com to bank.com whether or not the user meant it, so the server
                 * cannot tell an intended request from a forged one and needs a token the
                 * attacker's page cannot read.
                 *
                 * Nothing here is ambient. Authentication is an Authorization header that
                 * a client must set explicitly, using a token it obtained from a login
                 * response and stored itself. A cross-site form post or image tag cannot
                 * set that header, and same-origin policy stops evil.com from reading the
                 * token to add it. There is no ambient credential, so there is nothing
                 * for CSRF to exploit and a CSRF token would guard nothing.
                 *
                 * This reasoning collapses the moment the token moves into a cookie --
                 * including an httpOnly one, which is *more* vulnerable, not less, since
                 * JavaScript cannot read it to echo it back as a header. If a future
                 * change puts the token in a cookie, CSRF protection must come back on
                 * (and SameSite alone is a mitigation, not a substitute).
                 */
                .csrf(csrf -> csrf.disable())

                /*
                 * Stateless: no HttpSession is created or consulted. The token is the
                 * entire session state. This also removes session fixation as a category
                 * of bug, and means any instance can serve any request without sticky
                 * sessions or session replication.
                 */
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))

                // The API is token-authenticated and never renders HTML in a browser
                // context, so HTTP Basic and form login would only add attack surface and
                // a browser password prompt on 401.
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())

                .authorizeHttpRequests(auth -> auth
                        // Login must be reachable without a token, or nobody can obtain one.
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers("/actuator/health").permitAll()

                        // Default deny. Every endpoint added later is protected unless it
                        // is explicitly listed above -- a new controller cannot be
                        // accidentally public by omission.
                        .anyRequest().authenticated())

                /*
                 * Must be set explicitly. Having disabled httpBasic and formLogin above,
                 * Spring Security is left with no authentication mechanism to advertise
                 * and silently falls back to Http403ForbiddenEntryPoint -- so every
                 * request arriving without a token would answer 403 instead of 401. See
                 * ProblemAuthenticationEntryPoint for why that difference matters to a
                 * client holding an expired token.
                 *
                 * ExceptionTranslationFilter picks between these two by asking whether the
                 * caller is authenticated: anonymous goes to the entry point (401),
                 * authenticated-but-refused goes to the handler (403). Both arrive as the
                 * same AccessDeniedException from @PreAuthorize, so this routing is the
                 * only thing keeping the two statuses apart.
                 */
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))

                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /**
     * BCrypt at the default strength (10). Cost is deliberate: it is what makes an offline
     * attack against a stolen hash dump expensive per guess, which a fast hash like SHA-256
     * would not.
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
