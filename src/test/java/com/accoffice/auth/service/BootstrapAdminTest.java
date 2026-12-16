package com.accoffice.auth.service;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BootstrapAdminTest {
    @Mock UserRepository users;
    @Mock PasswordEncoder encoder;
    @Mock ApplicationEventPublisher events;
    @Mock JwtTokenProvider tokens;
    MockEnvironment env;
    BootstrapAdmin bootstrap;

    @BeforeEach
    void configure() {
        env = new MockEnvironment().withProperty("BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withProperty("BOOTSTRAP_ADMIN_PASSWORD", "admin123");
        bootstrap = new BootstrapAdmin(users, encoder, env, events, tokens);
    }

    private void run() {
        bootstrap.run(new DefaultApplicationArguments());
    }

    @Test
    void createsDevAdminWithTheConfiguredSimplePassword() {
        env.withProperty("DEV_LOGIN_ENABLED", "true");
        when(users.lockByLogin("admin")).thenReturn(Optional.empty());
        when(encoder.encode("admin123")).thenReturn("encoded");
        run();
        verify(users).save(argThat(user -> user.getUsername().equals("admin")
                && user.getPasswordHash().equals("encoded") && user.getRole() == UserRole.ADMIN && user.isActive()));
        verifyNoInteractions(tokens);
    }

    @Test
    void restoresDevAccountAndRevokesItsOldSessions() {
        env.withProperty("DEV_LOGIN_ENABLED", "true");
        User user = new User();
        user.setId(7L);
        user.setFullName("Existing name");
        user.setActive(false);
        user.setRole(UserRole.USER);
        when(users.lockByLogin("admin")).thenReturn(Optional.of(user));
        when(encoder.encode("admin123")).thenReturn("encoded");
        run();
        assertTrue(user.isActive());
        assertEquals(UserRole.ADMIN, user.getRole());
        assertEquals("Existing name", user.getFullName());
        assertEquals("encoded", user.getPasswordHash());
        verify(tokens).revokeAll(7L);
    }

    @Test
    void keepsUnchangedDevAccountAndItsSessions() {
        env.withProperty("DEV_LOGIN_ENABLED", "true");
        User user = new User();
        user.setId(7L);
        user.setRole(UserRole.ADMIN);
        user.setPasswordHash("encoded");
        when(users.lockByLogin("admin")).thenReturn(Optional.of(user));
        when(encoder.matches("admin123", "encoded")).thenReturn(true);
        run();
        verify(users, never()).save(any());
        verifyNoInteractions(tokens, events);
        verify(encoder, never()).encode(any());
    }

    @Test
    void regularBootstrapStillValidatesItsPassword() {
        assertThrows(BusinessException.class, this::run);
        verify(users, never()).save(any());
        verifyNoInteractions(tokens);
    }
}
