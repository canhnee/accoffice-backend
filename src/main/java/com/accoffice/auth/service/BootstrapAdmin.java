package com.accoffice.auth.service;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.security.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.time.OffsetDateTime;

@Component
@RequiredArgsConstructor
class BootstrapAdmin implements ApplicationRunner {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final Environment env;
    private final ApplicationEventPublisher events;
    private final JwtTokenProvider tokens;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String password = env.getProperty("BOOTSTRAP_ADMIN_PASSWORD");
        if (password == null || password.isBlank()) return;
        boolean devLogin = env.getProperty("DEV_LOGIN_ENABLED", Boolean.class, false);
        if (!devLogin && users.count() != 0) return;
        String username = env.getProperty("BOOTSTRAP_ADMIN_USERNAME", "admin").toLowerCase(Locale.ROOT);
        if (!username.matches("[a-z0-9._-]{3,80}")) throw new IllegalArgumentException("BOOTSTRAP_ADMIN_USERNAME");
        // The configured dev account is restored at startup for repeatable manual testing.
        if (!devLogin) PasswordPolicy.check(password);
        User admin = devLogin ? users.lockByLogin(username).orElseGet(User::new) : new User();
        boolean existing = admin.getId() != null;
        if (existing && admin.isActive() && admin.getRole() == UserRole.ADMIN
                && encoder.matches(password, admin.getPasswordHash())) return;
        admin.setUsername(username);
        if (!existing) admin.setFullName("Quản trị viên");
        admin.setRole(UserRole.ADMIN);
        admin.setActive(true);
        admin.setPasswordHash(encoder.encode(password));
        admin.setUpdatedAt(OffsetDateTime.now());
        users.save(admin);
        if (existing) tokens.revokeAll(admin.getId());
        events.publishEvent(new ActivityEvent(admin.getId(),
                devLogin ? "Cấu hình tài khoản dev" : "Khởi tạo quản trị", username, null));
    }
}
