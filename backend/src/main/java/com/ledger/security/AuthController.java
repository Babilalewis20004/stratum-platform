package com.ledger.security;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final TokenService tokens;

    public AuthController(TokenService tokens) {
        this.tokens = tokens;
    }

    /**
     * Exchanges HTTP Basic credentials for a bearer token. The portal calls this once at
     * login and then sends {@code Authorization: Bearer <token>}.
     */
    @PostMapping("/token")
    public TokenService.IssuedToken token(Authentication authentication) {
        return tokens.issue(authentication);
    }
}
