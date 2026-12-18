package com.accoffice.library.controller;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.accoffice.library.model.Article;
import com.accoffice.library.repository.ArticleRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/articles")
@RequiredArgsConstructor
public class ArticleController {
    private final ArticleRepository articles;
    private final ApplicationEventPublisher events;
    private final JdbcClient db;
    private final AiKnowledgeService aiKnowledge;

    public record Input(@NotBlank @Size(max=200) String title, @NotBlank @Size(max=100000) String bodyMarkdown) {}
    public record Summary(Long id, String title, OffsetDateTime updatedAt) {}
    public record ArticlePage(List<Summary> items, long totalElements, int totalPages) {}

    @GetMapping
    public ApiResponse<List<Article>> list() {
        return ApiResponse.success(articles.findAllByOrderByUpdatedAtDesc());
    }

    @GetMapping("/search")
    public ApiResponse<ArticlePage> search(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "15") int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(size, 1), 50);
        String cleanQ = q == null ? "" : q.strip();
        boolean hasQ = !cleanQ.isEmpty();
        String like = "%" + cleanQ.toLowerCase(Locale.ROOT) + "%";

        String where = hasQ ? " WHERE LOWER(title) LIKE ? OR LOWER(body_markdown) LIKE ?" : "";
        var countSpec = db.sql("SELECT COUNT(*) FROM articles" + where);
        if (hasQ) countSpec = countSpec.param(like).param(like);
        long total = countSpec.query(Long.class).single();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);

        var listSpec = db.sql("SELECT id, title, updated_at FROM articles" + where
                + " ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?");
        if (hasQ) listSpec = listSpec.param(like).param(like);
        listSpec = listSpec.param(safeSize).param((long) safePage * safeSize);

        List<Summary> items = listSpec.query((rs, rowNum) -> new Summary(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getObject("updated_at", OffsetDateTime.class)
        )).list();
        return ApiResponse.success(new ArticlePage(items, total, totalPages));
    }

    @GetMapping("/{id}")
    public ApiResponse<Article> get(@PathVariable Long id) {
        return ApiResponse.success(find(id));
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
        if (id != null) aiKnowledge.articleChanged(id);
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
        aiKnowledge.articleDeleted(id);
        articles.delete(article);
        events.publishEvent(new ActivityEvent(actor.id(), "Xóa hướng dẫn", article.getTitle(), http.getRemoteAddr()));
        return ApiResponse.success(null);
    }
}
