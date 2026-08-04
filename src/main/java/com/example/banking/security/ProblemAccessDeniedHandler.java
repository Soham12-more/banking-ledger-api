package com.example.banking.security;

import com.example.banking.web.ProblemResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Emits 403 for an authenticated caller who is not permitted.
 *
 * <p>Pairs with {@link ProblemAuthenticationEntryPoint}, and the split between them is
 * the 401-vs-403 distinction. {@code ExceptionTranslationFilter} routes an
 * {@link AccessDeniedException} here only when the caller is actually authenticated; if
 * the request was anonymous it goes to the entry point and becomes a 401 instead. That
 * routing is what makes "no token" and "wrong customer" produce different, correct
 * statuses even though both surface as the same exception type from {@code @PreAuthorize}.
 *
 * <p>The body deliberately does not say which resource was refused or why. Saying "you do
 * not own account 4102" would confirm the account exists -- and for a CUSTOMER the
 * ownership predicate cannot distinguish "not yours" from "no such account" anyway, so
 * naming either would invent a distinction the check never made.
 */
@Component
public class ProblemAccessDeniedHandler implements AccessDeniedHandler {

    private final ProblemResponseWriter problemWriter;

    public ProblemAccessDeniedHandler(ProblemResponseWriter problemWriter) {
        this.problemWriter = problemWriter;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {

        problemWriter.write(request, response, HttpStatus.FORBIDDEN,
                "access-denied", "You do not have permission to perform this action");
    }
}
