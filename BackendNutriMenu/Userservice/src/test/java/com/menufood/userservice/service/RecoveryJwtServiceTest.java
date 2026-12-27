package com.menufood.userservice.service;

import com.menufood.userservice.config.JwtConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static com.menufood.userservice.service.RecoveryJwtService.Purpose.*;

class RecoveryJwtServiceTest {
    @Test
    void tokensAreUniqueAndBoundToRecoveryStep() throws Exception {
        var config = new JwtConfiguration();
        var key = config.signingKey("", "", "development");
        String issuer = "https://nutrimenu.test";
        var service = new RecoveryJwtService(config.jwtEncoder(key), key, issuer, "nutrimenu");
        var accessDecoder = config.jwtDecoder(key, issuer, "nutrimenu");
        var verify = service.issue(VERIFY_OTP);
        var reset = service.issue(RESET_PASSWORD);
        service.validate(verify, VERIFY_OTP);
        service.validate(reset, RESET_PASSWORD);
        assertNotEquals(verify, service.issue(VERIFY_OTP));
        assertThrows(ResponseStatusException.class, () -> service.validate(verify, RESET_PASSWORD));
        assertThrows(ResponseStatusException.class, () -> service.validate(reset, VERIFY_OTP));
        assertThrows(JwtException.class, () -> accessDecoder.decode(reset));
    }
}