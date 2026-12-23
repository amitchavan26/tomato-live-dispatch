package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.Set;
import java.util.UUID;

@Service
public class JwtService {

    private static final Set<String> KNOWN_DEV_SECRETS = Set.of(
            "change-me-dev-only",
            "change-me-dev-only-jwt-secret-must-be-replaced-in-production"
    );

    private final byte[] signingKey;
    private final long expirationMs;

    @Autowired
    public JwtService(
            @Value("${jwt.secret}") String secret,
            @Value("${jwt.expiration:86400000}") long expirationMs,
            Environment environment) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET must not be blank");
        }
        boolean strict = environment != null && (
                environment.acceptsProfiles(Profiles.of("prod"))
                        || Boolean.parseBoolean(environment.getProperty("jwt.require-strong-secret", "false"))
        );
        if (strict) {
            if (KNOWN_DEV_SECRETS.contains(secret.trim())) {
                throw new IllegalStateException("Production requires a non-default JWT_SECRET");
            }
            if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalStateException("Production JWT_SECRET must be at least 32 bytes");
            }
        }
        this.signingKey = deriveKey(secret);
        this.expirationMs = expirationMs;
    }

    public JwtService(String secret, long expirationMs) {
        this(secret, expirationMs, null);
    }

    public String generateToken(User user) {
        Instant now = Instant.now();
        Instant expiry = now.plusMillis(expirationMs);

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(user.getId().toString())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expiry))
                .build();

        try {
            SignedJWT signedJWT = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            signedJWT.sign(new MACSigner(signingKey));
            return signedJWT.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Failed to sign JWT token", e);
        }
    }

    public AuthenticatedUser parseAndValidate(String token) {
        try {
            SignedJWT signedJWT = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(signedJWT.getHeader().getAlgorithm())) {
                throw new BadCredentialsException("Unsupported JWT algorithm");
            }
            if (!signedJWT.verify(new MACVerifier(signingKey))) {
                throw new BadCredentialsException("Invalid JWT signature");
            }

            JWTClaimsSet claims = signedJWT.getJWTClaimsSet();
            Date expiration = claims.getExpirationTime();
            if (expiration == null || !expiration.after(Date.from(Instant.now()))) {
                throw new BadCredentialsException("JWT token has expired");
            }

            String subject = claims.getSubject();
            String email = claims.getStringClaim("email");
            String roleStr = claims.getStringClaim("role");
            if (subject == null || email == null || roleStr == null) {
                throw new BadCredentialsException("Missing required JWT claims");
            }

            UUID userId = UUID.fromString(subject);
            UserRole role = UserRole.valueOf(roleStr);
            return new AuthenticatedUser(userId, email, role);
        } catch (ParseException | JOSEException | IllegalArgumentException e) {
            throw new BadCredentialsException("Invalid JWT token");
        }
    }

    private static byte[] deriveKey(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
