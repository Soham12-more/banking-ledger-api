package com.example.banking.web;

import com.example.banking.exception.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

/**
 * Maps the typed exception hierarchy onto RFC 7807 {@code application/problem+json}.
 *
 * <p><b>Step 1 scope.</b> This covers exceptions thrown from controllers and the services
 * behind them. It does NOT cover authentication and authorization failures, which are
 * raised inside the security filter chain -- before any controller is invoked -- and
 * therefore never reach a {@code @RestControllerAdvice} at all. Those need an
 * AuthenticationEntryPoint and an AccessDeniedHandler, which land in Step 3 along with
 * the verification that their bodies are structurally identical to these.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final String PROBLEM_TYPE_BASE = "https://banking.example/problems/";

    @ExceptionHandler(BankingException.class)
    public ProblemDetail handleBankingException(BankingException exception) {
        HttpStatus status = statusFor(exception);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, exception.getMessage());
        problem.setType(URI.create(PROBLEM_TYPE_BASE + exception.getProblemType()));
        problem.setTitle(titleFor(status));
        return problem;
    }

    /**
     * The status mapping lives here, in the web layer, rather than as a field on the
     * exceptions.
     *
     * The exception hierarchy is domain vocabulary -- "there is not enough money", "this
     * key is in flight" -- and those facts are true regardless of whether anyone is
     * speaking HTTP. Putting an HttpStatus on them would drag a web dependency into the
     * domain and would have to be reinvented if the same services were ever driven by
     * something other than a controller.
     */
    private HttpStatus statusFor(BankingException exception) {
        return switch (exception) {
            case AccountNotFoundException ignored -> HttpStatus.NOT_FOUND;

            // In flight, or superseded by another attempt on the same key. Both mean
            // "the state is contested, re-read and decide" rather than a client error.
            case IdempotencyConflictException ignored -> HttpStatus.CONFLICT;
            case StaleClaimException ignored -> HttpStatus.CONFLICT;

            // The request is syntactically fine but semantically impossible to honour.
            case IdempotencyKeyReuseException ignored -> HttpStatus.UNPROCESSABLE_ENTITY;

            case InvalidCredentialsException ignored -> HttpStatus.UNAUTHORIZED;

            // Business-rule rejections of a well-formed request.
            case InsufficientFundsException ignored -> HttpStatus.UNPROCESSABLE_ENTITY;
            case AccountFrozenException ignored -> HttpStatus.CONFLICT;

            // Malformed requests.
            case InvalidAmountException ignored -> HttpStatus.BAD_REQUEST;
            case SameAccountTransferException ignored -> HttpStatus.BAD_REQUEST;
            case CurrencyMismatchException ignored -> HttpStatus.BAD_REQUEST;

            default -> HttpStatus.BAD_REQUEST;
        };
    }

    private String titleFor(HttpStatus status) {
        return status.getReasonPhrase();
    }
}
