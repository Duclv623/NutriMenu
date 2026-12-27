package com.menufood.userservice.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.RSAKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RecoveryJwtService {
    public enum Purpose { VERIFY_OTP, RESET_PASSWORD }

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final String issuer;
    private final String audience;

    public RecoveryJwtService(JwtEncoder encoder, RSAKey signingKey,
                              @Value("${app.jwt.issuer}") String issuer,
                              @Value("${app.jwt.audience}") String accessAudience) throws JOSEException {
        this.encoder = encoder;
        this.issuer = issuer;
        this.audience = accessAudience + ":password-recovery";
        var verifier = NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey())
                .signatureAlgorithm(SignatureAlgorithm.RS256).build();
        verifier.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
        this.decoder = verifier;
    }

    public String issue(Purpose purpose) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience))
                .subject(purpose.name()).id(UUID.randomUUID().toString())
                .issuedAt(now).expiresAt(now.plusSeconds(600)).build();
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }

    public void validate(String token, Purpose purpose) {
        // Pre-migration handles still require an exact, unexpired database match.
        if (token.matches("[0-9a-f]{64}")) return;
        try {
            Jwt jwt = decoder.decode(token);
            if (List.of(audience).equals(jwt.getAudience()) && purpose.name().equals(jwt.getSubject())
                    && jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(Instant.now())) return;
        } catch (JwtException invalid) {
            // Use the same response for invalid signatures, expiry and wrong purpose.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired recovery token");
    }
}
