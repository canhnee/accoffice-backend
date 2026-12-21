package com.accoffice.ai.controller;

import com.accoffice.ai.rag.DocumentReviewService;
import com.accoffice.ai.rag.AiPreferences;
import com.accoffice.ai.rag.DocumentReviewService.*;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api")
public class DocumentReviewController {
    private final DocumentReviewService service;

    private final AiPreferences preferences;

    public DocumentReviewController(DocumentReviewService service, AiPreferences preferences) {
        this.preferences = preferences;
        this.service = service;
    }

    @GetMapping("/ai/documents")
    public ApiResponse<List<Document>> documents(@AuthenticationPrincipal UserPrincipal user, @RequestParam LocalDate date) {
        return ApiResponse.success(service.documents(user.id(), date));
    }

    @PostMapping("/ai/documents/review")
    public ApiResponse<Review> review(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody Request request) {
        return ApiResponse.success(service.review(user.id(), request));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/admin/ai/documents/{id}")
    public ApiResponse<Approval> approval(@PathVariable long id) {
        return ApiResponse.success(service.approval(id));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/admin/ai/documents/{id}")
    public ApiResponse<Boolean> approve(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long id,
                                        @RequestBody @Valid Approval approval) {
        service.approve(actor.id(), id, approval);
        return ApiResponse.success(true);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/admin/ai/documents/{id}")
    public ApiResponse<Boolean> withdraw(@PathVariable long id, @RequestParam String version) {
        service.withdraw(id, version);
        return ApiResponse.success(true);
    }

    @GetMapping("/ai/preferences")
    public ApiResponse<AiPreferences.Settings> preferences(@AuthenticationPrincipal UserPrincipal user) {
        return ApiResponse.success(preferences.settings(user.id()));
    }

    @PutMapping("/ai/preferences/excel")
    public ApiResponse<Boolean> excel(@AuthenticationPrincipal UserPrincipal user, @RequestParam boolean enabled) {
        preferences.excel(user.id(), enabled);
        return ApiResponse.success(enabled);
    }

    @PutMapping("/ai/reminders/{id}")
    public ApiResponse<Boolean> schedule(@AuthenticationPrincipal UserPrincipal user, @PathVariable long id,
                                         @Valid @RequestBody AiPreferences.Schedule input) {
        preferences.schedule(user.id(), id, input);
        return ApiResponse.success(true);
    }

    @DeleteMapping("/ai/reminders/{id}")
    public ApiResponse<Boolean> cancel(@AuthenticationPrincipal UserPrincipal user, @PathVariable long id) {
        preferences.cancel(user.id(), id);
        return ApiResponse.success(true);
    }
}
