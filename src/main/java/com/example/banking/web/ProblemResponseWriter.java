package com.example.banking.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;

/**
 * Writes an RFC 7807 problem response directly to the servlet response.
 *
 * Needed because failures raised inside the security filter chain happen before any
 * controller is invoked, so Spring MVC's message converters and
 * {@code @RestControllerAdvice} never see them. Left to itself, Spring Security emits an
 * empty body with a bare status code, which means an API that is careful about error
 * shapes everywhere else suddenly is not, precisely at the boundary clients hit first.
 *
 * <p>This class exists so the filter-chain handlers and {@link ApiExceptionHandler}
 * cannot drift: both build a {@link ProblemDetail} with the same type URI base and the
 * same field set, and Step 3 asserts the two are structurally identical rather than
 * merely similar.
 */
@Component
public class ProblemResponseWriter {

    static final String PROBLEM_TYPE_BASE = "https://banking.example/problems/";

    private final ObjectMapper objectMapper;

    public ProblemResponseWriter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void write(HttpServletRequest request, HttpServletResponse response,
                      HttpStatus status, String problemType, String detail) throws IOException {

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(PROBLEM_TYPE_BASE + problemType));
        problem.setTitle(status.getReasonPhrase());
        problem.setInstance(URI.create(request.getRequestURI()));

        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
