package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * Controlled development/bootstrap administrator provisioning via environment variables.
 * Disabled by default (admin.seed.enabled=false).
 */
@Component
@ConditionalOnProperty(name = "admin.seed.enabled", havingValue = "true")
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapRunner.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final String adminEmail;
    private final String adminPassword;

    public AdminBootstrapRunner(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            @Value("${admin.seed.email:}") String adminEmail,
            @Value("${admin.seed.password:}") String adminPassword) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (adminEmail == null || adminEmail.isBlank() || adminPassword == null || adminPassword.length() < 8) {
            throw new IllegalStateException("ADMIN_EMAIL and ADMIN_PASSWORD (min 8 chars) are required when ADMIN_SEED_ENABLED=true");
        }
        String normalizedEmail = adminEmail.trim().toLowerCase(Locale.ROOT);
        if (!userRepository.existsByEmail(normalizedEmail)) {
            userRepository.save(new User(normalizedEmail, passwordEncoder.encode(adminPassword), UserRole.ADMIN));
            log.info("Provisioned bootstrap ADMIN account for {}", normalizedEmail);
        }
    }
}
