package com.accoffice.admin.controller;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.auth.service.PasswordPolicy;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.JwtTokenProvider;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.PersonalStorageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class UserAdminController {
    private final UserRepository users;
    private final JwtTokenProvider tokens;
    private final PasswordEncoder encoder;
    private final ApplicationEventPublisher events;
    private final PersonalStorageService personalStorage;

    public record Create(@NotBlank @Pattern(regexp = "[a-zA-Z0-9._-]{3,80}") String username,
                         @NotBlank @Size(max = 120) String fullName,
                         @Email @Size(max = 254) String email,
                         @NotNull UserRole role, @NotBlank String password) {}
    public record Update(@NotBlank @Size(max = 120) String fullName,
                         @Email @Size(max = 254) String email,
                         @NotNull UserRole role, @NotNull Boolean active) {}
    public record Account(long id, String username, String fullName, String email, UserRole role, boolean active) {
        String summary() {
            return username + " · " + fullName + (email == null ? "" : " · " + email)
                    + (role == UserRole.ADMIN ? " · Quản trị" : " · Kế toán")
                    + (active ? " · Hoạt động" : " · Đã khóa");
        }

        static Account of(User u) {
            return new Account(u.getId(), u.getUsername(), u.getFullName(), u.getEmail(), u.getRole(), u.isActive());
        }
    }

    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> duplicate() {
        return org.springframework.http.ResponseEntity.status(409)
                .body(ApiResponse.error("CONFLICT", "Tên đăng nhập hoặc email đã tồn tại"));
    }

    @GetMapping
    public ApiResponse<List<Account>> list() {
        return ApiResponse.success(users.findAll(Sort.by("username")).stream().map(Account::of).toList());
    }

    @PostMapping
    @Transactional
    public ApiResponse<Account> create(@Valid @RequestBody Create input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        PasswordPolicy.check(input.password());
        User user = new User();
        user.setUsername(input.username().toLowerCase(Locale.ROOT));
        user.setPasswordHash(encoder.encode(input.password()));
        return save(user, new Update(input.fullName(), input.email(), input.role(), true), actor, http);
    }

    @PutMapping("/{id}")
    @Transactional
    public ApiResponse<Account> update(@PathVariable Long id, @Valid @RequestBody Update input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        // Lock both accounts in a stable order to prevent two admins disabling each other concurrently.
        User first = users.lockById(Math.min(actor.id(), id)).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        User second = users.lockById(Math.max(actor.id(), id)).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        User current = first.getId().equals(actor.id()) ? first : second;
        if (!current.isActive() || current.getRole() != UserRole.ADMIN) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (actor.id().equals(id) && (!input.active() || input.role() != UserRole.ADMIN)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Không thể tự khóa hoặc tự hạ quyền");
        }
        User user = first.getId().equals(id) ? first : second;
        if (!input.active() || user.getRole() != input.role()) tokens.revokeAll(id);
        if (!input.active()) personalStorage.cancelUserReservedUploads(id);
        return save(user, input, actor, http);
    }

    private ApiResponse<Account> save(User user, Update input, UserPrincipal actor, HttpServletRequest http) {
        Account before = user.getId() == null ? null : Account.of(user);
        String email = input.email() == null || input.email().isBlank() ? null : input.email().toLowerCase(Locale.ROOT);
        if (email != null && users.existsByEmailIgnoreCaseAndIdNot(email, user.getId() == null ? -1L : user.getId())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Email đã tồn tại");
        }
        user.setFullName(input.fullName().strip());
        user.setEmail(email);
        user.setActive(input.active());
        user.setRole(input.role());
        user.setUpdatedAt(OffsetDateTime.now());
        Account after = Account.of(users.saveAndFlush(user));
        events.publishEvent(new ActivityEvent(actor.id(), before == null ? "Tạo tài khoản" : "Sửa tài khoản",
                before == null ? after.summary() : before.summary() + " → " + after.summary(), http.getRemoteAddr()));
        return ApiResponse.success(after);
    }
}
