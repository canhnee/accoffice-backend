package com.accoffice.auth.service;

import com.accoffice.auth.dto.request.ChangePasswordRequest;
import com.accoffice.auth.dto.request.LoginRequest;
import com.accoffice.auth.dto.request.RefreshRequest;
import com.accoffice.auth.dto.response.LoginResponse;
import com.accoffice.auth.dto.response.UserProfileResponse;
import com.accoffice.auth.model.User;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.JwtTokenProvider;
import com.accoffice.common.security.UserPrincipal;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtTokenProvider tokens;
    private final ApplicationEventPublisher events;
    private final LoginAttempts attempts;
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder encoder, JwtTokenProvider tokens,
                       ApplicationEventPublisher events, LoginAttempts attempts) {
        this.users = users;
        this.encoder = encoder;
        this.tokens = tokens;
        this.events = events;
        this.attempts = attempts;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    // Persist failed attempts even when returning a business error.
    @Transactional(noRollbackFor = BusinessException.class)
    public LoginResponse login(LoginRequest request, String ip) {
        String login = request.username().strip().toLowerCase(Locale.ROOT);
        attempts.lockIp(ip);
        User user = users.lockByLogin(login).orElse(null);
        String key = user == null ? login : user.getUsername();
        attempts.check(key, ip);
        boolean matches = request.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72
                && encoder.matches(request.password(), user == null ? dummyHash : user.getPasswordHash());
        if (!matches || user == null) {
            attempts.failed(key, ip);
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Sai tài khoản hoặc mật khẩu");
        }
        if (!user.isActive()) throw new BusinessException(ErrorCode.FORBIDDEN, "Tài khoản đã bị khóa");
        attempts.clear(key);
        var sessionTokens = tokens.generateSessionTokens(user);
        events.publishEvent(new ActivityEvent(user.getId(), "Đăng nhập", user.getUsername(), ip));
        return new LoginResponse(sessionTokens.accessToken(), sessionTokens.refreshToken(), toProfile(user));
    }

    @Transactional
    public LoginResponse refresh(RefreshRequest request) {
        var refreshed = tokens.refreshSession(request.refreshToken());
        User user = users.findById(refreshed.userId())
                .filter(User::isActive)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "Phiên làm việc đã hết hạn. Vui lòng đăng nhập lại."));
        return new LoginResponse(refreshed.tokens().accessToken(), refreshed.tokens().refreshToken(), toProfile(user));
    }

    public UserProfileResponse getProfile(Long id) {
        return toProfile(users.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));
    }

    @Transactional
    public void logout(UserPrincipal user, boolean all, String ip) {
        if (all) tokens.revokeAll(user.id());
        else tokens.revoke(user);
        events.publishEvent(new ActivityEvent(user.id(), "Đăng xuất", all ? "Mọi thiết bị" : "Phiên hiện tại", ip));
    }

    @Transactional
    public void changePassword(Long id, ChangePasswordRequest request, String ip) {
        User user = users.lockById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (request.oldPassword().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72
                || !encoder.matches(request.oldPassword(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Mật khẩu cũ không chính xác");
        }
        PasswordPolicy.check(request.newPassword());
        if (request.oldPassword().equals(request.newPassword())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Mật khẩu mới phải khác mật khẩu cũ");
        }
        user.setPasswordHash(encoder.encode(request.newPassword()));
        user.setUpdatedAt(OffsetDateTime.now());
        tokens.revokeAll(id);
        events.publishEvent(new ActivityEvent(id, "Đổi mật khẩu", user.getUsername(), ip));
    }

    private UserProfileResponse toProfile(User u) {
        return new UserProfileResponse(u.getId(), u.getUsername(), u.getFullName(), u.getRole().name());
    }
}
