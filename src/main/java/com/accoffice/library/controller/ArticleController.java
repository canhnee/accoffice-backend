package com.accoffice.library.controller;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.model.Article;
import com.accoffice.library.repository.ArticleRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/articles")
@RequiredArgsConstructor
public class ArticleController {
    private final ArticleRepository articles;
    private final ApplicationEventPublisher events;

    public record Input(@NotBlank @Size(max=200) String title, @NotBlank @Size(max=100000) String bodyMarkdown) {}

    @GetMapping
    public ApiResponse<List<Article>> list() {
        return ApiResponse.success(articles.findAllByOrderByUpdatedAtDesc());
    }

    private Article find(Long id) {
        return articles.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    @PostMapping({"", "/{id}"})
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<Article> save(@PathVariable(required=false) Long id, @Valid @RequestBody Input input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        Article article = id == null ? new Article() : find(id);
        if (id == null) article.setCreatedBy(actor.id());
        article.setTitle(input.title().strip());
        article.setBodyMarkdown(input.bodyMarkdown());
        article.setUpdatedAt(OffsetDateTime.now());
        articles.save(article);
        events.publishEvent(new ActivityEvent(actor.id(), id == null ? "Thêm hướng dẫn" : "Sửa hướng dẫn",
                article.getTitle(), http.getRemoteAddr()));
        return ApiResponse.success(article);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<Void> delete(@PathVariable Long id, @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        Article article = find(id);
        articles.delete(article);
        events.publishEvent(new ActivityEvent(actor.id(), "Xóa hướng dẫn", article.getTitle(), http.getRemoteAddr()));
        return ApiResponse.success(null);
    }
}
