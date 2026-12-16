package com.accoffice.auth.service;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.event.ActivityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Component
@RequiredArgsConstructor
class BootstrapAdmin implements ApplicationRunner {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final Environment env;
    private final ApplicationEventPublisher events;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String password = env.getProperty("BOOTSTRAP_ADMIN_PASSWORD");
        if (password == null || password.isBlank() || users.count() != 0) return;
        String username = env.getProperty("BOOTSTRAP_ADMIN_USERNAME", "admin").toLowerCase(Locale.ROOT);
        if (!username.matches("[a-z0-9._-]{3,80}")) throw new IllegalArgumentException("BOOTSTRAP_ADMIN_USERNAME");
        PasswordPolicy.check(password);
        User admin = new User();
        admin.setUsername(username);
        admin.setFullName("Quản trị viên");
        admin.setRole(UserRole.ADMIN);
        admin.setPasswordHash(encoder.encode(password));
        users.save(admin);
        events.publishEvent(new ActivityEvent(admin.getId(), "Khởi tạo quản trị", username, null));
    }
}
