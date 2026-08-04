package com.example.banking.security;

import com.example.banking.web.ProblemResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Emits 401 for unauthenticated requests.
 *
 * <p>This has to be configured explicitly, and getting it wrong is easy. With
 * {@code httpBasic} and {@code formLogin} disabled -- correct for a token API, since
 * neither should be reachable -- Spring Security has no authentication mechanism left to
 * point an unauthenticated caller at, and falls back to {@code Http403ForbiddenEntryPoint}.
 * Every request with no token then returns <b>403 Forbidden</b> instead of 401.
 *
 * <p>That is not a cosmetic difference. 401 means "authenticate and try again" and is what
 * tells a client its token is missing or expired, so it knows to log in or refresh. 403
 * means "you are authenticated and still not allowed", which tells a client to give up.
 * Returning 403 to an expired token sends a client into a permanent failure state over
 * something a refresh would have fixed.
 *
 * <p>The response body deliberately says nothing about which check failed. Missing token,
 * malformed token, bad signature, expired token and disabled account all produce the same
 * 401 -- distinguishing them would tell an attacker which part of a forged token to fix
 * next.
 */
@Component
public class ProblemAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ProblemResponseWriter problemWriter;

    public ProblemAuthenticationEntryPoint(ProblemResponseWriter problemWriter) {
        this.problemWriter = problemWriter;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {

        problemWriter.write(request, response, HttpStatus.UNAUTHORIZED,
                "unauthenticated", "Authentication is required to access this resource");
    }
}
