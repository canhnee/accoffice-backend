package com.accoffice.document.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.document.model.Template;
import com.accoffice.document.repository.TemplateRepository;
import com.accoffice.document.service.DkkdOcrService;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.StorageCoreService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.*;
import java.util.zip.ZipInputStream;

@RestController
@RequestMapping("/api/templates")
@RequiredArgsConstructor
public class TemplateController {
    private final TemplateRepository templates;
    private final StorageCoreService storage;
    private final ObjectMapper mapper;
    private final ApplicationEventPublisher events;
    private final JdbcClient db;
    private final DkkdOcrService dkkdOcr;

    public record Field(@Min(0) int id, @NotBlank @Size(max=160) String label,
                        @NotNull @Pattern(regexp="[a-z][a-z0-9_]{0,63}") String key,
                        @NotNull @Pattern(regexp="dots|cell|colon|checkbox") String kind, boolean required) {}
    public record Config(@NotBlank @Size(max=200) String name, @NotNull @Pattern(regexp="FORM|CONTRACT") String category,
                         @NotNull @Size(max=80) String provider, @NotNull @Size(max=300) List<@NotNull @Valid Field> fields) {}

    @GetMapping
    public ApiResponse<List<Template>> list() {
        return ApiResponse.success(templates.findAllByOrderByCategoryAscNameAsc());
    }

    @GetMapping("/entities")
    public ApiResponse<JsonNode> entities() throws IOException {
        return ApiResponse.success(mapper.readTree(db.sql(
                "SELECT value_json::text FROM system_settings WHERE setting_key='legal_entities'")
                .query(String.class).single()));
    }

    @GetMapping(value="/{id}/original", produces="application/octet-stream")
    public byte[] original(@PathVariable long id) throws IOException {
        var template = templates.findById(id).orElseThrow(() ->
                new BusinessException(ErrorCode.NOT_FOUND, "Mẫu không còn tồn tại."));
        try (var stream = storage.openObject(template.getMinioKey())) {
            return stream.readAllBytes();
        }
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Template> publish(@Valid @RequestPart Config config, @RequestPart MultipartFile file,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest request) throws IOException {
        if (file.getSize() > 10 * 1024 * 1024 || file.getOriginalFilename() == null ||
                !file.getOriginalFilename().toLowerCase(Locale.ROOT).endsWith(".docx")) throw invalid();
        byte[] data = file.getBytes();
        validateArchive(data);
        var ids = new HashSet<Integer>();
        for (Field field : config.fields()) {
            if (!ids.add(field.id()) || field.key().equals("constructor"))
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Cấu hình ô điền không hợp lệ.");
        }
        var template = new Template();
        template.setName(config.name().strip());
        template.setCategory(config.category());
        template.setProvider(config.provider().strip());
        template.setCreatedBy(actor.id());
        template.setFields(mapper.valueToTree(config.fields()));
        var storedFile = storage.storeCompanyTemplate(template.getName(), data, actor.id());
        template.setFileId(storedFile.getId());
        template.setMinioKey(storedFile.getMinioKey());
        template.setOrigMinioKey(storedFile.getMinioKey());
        try {
            templates.saveAndFlush(template);
        } catch (RuntimeException ex) {
            storage.enqueueCleanup(storedFile.getMinioKey(), 0);
            throw ex;
        }
        events.publishEvent(new ActivityEvent(actor.id(), "Công bố mẫu Word", "DOC #" + template.getId(), request.getRemoteAddr()));
        return ApiResponse.success(template);
    }

    @PostMapping("/ocr-dkkd")
    public ApiResponse<DkkdOcrService.DkkdData> ocrDkkd(@RequestPart("files") List<MultipartFile> files,
            @RequestParam boolean consent, @RequestParam UUID requestId,
            @AuthenticationPrincipal UserPrincipal actor) throws IOException {
        return ApiResponse.success(dkkdOcr.extract(files, consent, actor.id(), requestId));
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT, "Cần mẫu DOCX hợp lệ, tối đa 10 MB, không chứa macro hoặc đối tượng nhúng.");
    }

    private static void validateArchive(byte[] data) {
        Set<String> parts = new HashSet<>();
        byte[] buffer = new byte[8192];
        int total = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String path = entry.getName().toLowerCase(Locale.ROOT);
                if (!parts.add(path) || parts.size() > 2000 || path.contains("..") || path.contains("vbaproject")
                        || path.contains("embeddings/") || path.contains("activex/")) throw invalid();
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    total += count;
                    if (total > 40 * 1024 * 1024) throw invalid();
                }
            }
        } catch (IOException | IllegalArgumentException ex) {
            throw invalid();
        }
        if (!parts.contains("word/document.xml") || !parts.contains("[content_types].xml")) throw invalid();
    }
}
