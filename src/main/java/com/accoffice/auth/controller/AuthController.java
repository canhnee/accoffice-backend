package com.accoffice.auth.controller;

import com.accoffice.auth.dto.request.ChangePasswordRequest;
import com.accoffice.auth.dto.request.LoginRequest;
import com.accoffice.auth.dto.request.RefreshRequest;
import com.accoffice.auth.dto.response.LoginResponse;
import com.accoffice.auth.dto.response.UserProfileResponse;
import com.accoffice.auth.service.AuthService;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        return ApiResponse.success(authService.login(request, http.getRemoteAddr()));
    }

    @PostMapping("/refresh")
    public ApiResponse<LoginResponse> refresh(@Valid @RequestBody RefreshRequest request) {
        return ApiResponse.success(authService.refresh(request));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@AuthenticationPrincipal UserPrincipal principal,
                                    @RequestParam(defaultValue = "false") boolean all, HttpServletRequest http) {
        authService.logout(principal, all, http.getRemoteAddr());
        return ApiResponse.success(null);
    }

    @GetMapping("/me")
    public ApiResponse<UserProfileResponse> me(@AuthenticationPrincipal UserPrincipal principal) {
        return ApiResponse.success(authService.getProfile(principal.id()));
    }

    @PostMapping("/change-password")
    public ApiResponse<Void> changePassword(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody ChangePasswordRequest request,
            HttpServletRequest http
    ) {
        authService.changePassword(principal.id(), request, http.getRemoteAddr());
        return ApiResponse.success(null);
    }
}
