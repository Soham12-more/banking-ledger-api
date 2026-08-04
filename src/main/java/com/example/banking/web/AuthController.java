package com.example.banking.web;

import com.example.banking.security.AuthenticationService;
import com.example.banking.security.JwtService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthenticationService authenticationService;

    public AuthController(AuthenticationService authenticationService) {
        this.authenticationService = authenticationService;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        JwtService.IssuedToken issued = authenticationService.login(request.email(), request.password());

        return ResponseEntity.ok(new LoginResponse(
                issued.token(),
                "Bearer",
                issued.ttl().toSeconds(),
                issued.expiresAt()));
    }

    public record LoginRequest(
            @NotBlank String email,
            @NotBlank String password) {
    }

    /**
     * Note what is absent: no customer id, name, email or role.
     *
     * The client can decode those from the token if it needs them, and echoing them here
     * would mean a login response body that differs by account -- another small
     * enumeration surface, and one more place for details to leak into client logs.
     */
    public record LoginResponse(
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            Instant expiresAt) {
    }
}
