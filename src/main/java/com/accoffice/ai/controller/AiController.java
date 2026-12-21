package com.accoffice.ai.controller;

import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.chat.AiChatService;
import com.accoffice.ai.export.AiExportService;
import com.accoffice.ai.ocr.AiOcrService;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/ai")
public class AiController {
    private final AiOcrService ocr;
    private final AiUsageService usage;
    private final AiKnowledgeService knowledge;
    private final AiGatewayClient gateway;
    private final AiChatService chat;
    private final AiExportService exports;

    public AiController(AiOcrService ocr, AiUsageService usage, AiKnowledgeService knowledge,
                        AiGatewayClient gateway, AiChatService chat, AiExportService exports) {
        this.ocr=ocr; this.usage=usage; this.knowledge=knowledge; this.gateway=gateway; this.chat=chat; this.exports=exports;
    }

    public record OcrRequest(@NotBlank String documentType, boolean consent, @jakarta.validation.constraints.NotNull UUID requestId) {}
    public record OcrResponse(String documentType, java.util.Map<String, String> fields, String model) {}

    @GetMapping("/conversations")
    public ApiResponse<List<AiChatService.Conversation>> conversations(@RequestParam(required=false) String q,
            @AuthenticationPrincipal UserPrincipal actor) { return ApiResponse.success(chat.list(actor.id(), q)); }
    @PostMapping("/conversations")
    public ApiResponse<AiChatService.Conversation> createConversation(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(chat.create(actor.id()));
    }
    @GetMapping("/conversations/{id}/messages")
    public ApiResponse<List<AiChatService.Message>> messages(@PathVariable UUID id,
            @AuthenticationPrincipal UserPrincipal actor) { return ApiResponse.success(chat.messages(actor.id(), id)); }
    @PatchMapping("/conversations/{id}")
    public ApiResponse<AiChatService.Conversation> rename(@PathVariable UUID id,
            @Valid @RequestBody AiChatService.Rename input, @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(chat.rename(actor.id(), id, input.title()));
    }
    @DeleteMapping("/conversations/{id}")
    public ApiResponse<Void> delete(@PathVariable UUID id, @AuthenticationPrincipal UserPrincipal actor) {
        chat.delete(actor.id(), id); return ApiResponse.success(null);
    }
    @PostMapping(value="/chat/stream", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> send(@Valid @RequestBody AiChatService.Send input,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(chat.send(actor.id(), input));
    }
    @PostMapping("/chat/stop")
    public ApiResponse<Void> stop(@RequestParam UUID requestId, @AuthenticationPrincipal UserPrincipal actor) {
        chat.stop(actor.id(), requestId); return ApiResponse.success(null);
    }

    @PostMapping(value = "/ocr", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<OcrResponse> ocr(@RequestPart("files") List<MultipartFile> files,
            @Valid @RequestPart("request") OcrRequest request, @AuthenticationPrincipal UserPrincipal actor) throws java.io.IOException {
        var result = ocr.extract(files, request.documentType(), request.consent(), actor.id(), request.requestId());
        return ApiResponse.success(new OcrResponse(result.documentType(), result.fields(), result.model()));
    }

    @GetMapping("/usage")
    public ApiResponse<AiUsageService.Usage> usage(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(usage.usage(actor.id()));
    }

    @GetMapping("/knowledge/{messageId}/{citation}")
    public ApiResponse<AiKnowledgeService.SearchResult> source(@PathVariable UUID messageId,
            @PathVariable int citation, @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(knowledge.openSource(actor.id(), messageId, citation));
    }

    @GetMapping("/conversations/{id}/exports")
    public ApiResponse<List<AiExportService.ExportSummary>> conversationExports(@PathVariable UUID id,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(exports.listByConversation(actor.id(), id));
    }
    @PostMapping("/exports/{exportId}/confirm")
    public ApiResponse<AiExportService.ExportSummary> confirmExport(@PathVariable UUID exportId,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(exports.confirm(actor.id(), exportId));
    }
    @PostMapping("/exports/{exportId}/cancel")
    public ApiResponse<AiExportService.ExportSummary> cancelExport(@PathVariable UUID exportId,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(exports.cancel(actor.id(), exportId));
    }
    @GetMapping("/exports/{exportId}/download")
    public ResponseEntity<org.springframework.core.io.Resource> downloadExport(@PathVariable UUID exportId,
            @AuthenticationPrincipal UserPrincipal actor) {
        var payload = exports.download(actor.id(), exportId);
        var disposition = org.springframework.http.ContentDisposition.attachment()
                .filename(payload.filename(), java.nio.charset.StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(payload.contentType()))
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(payload.size())
                .body(payload.resource());
    }

    @GetMapping("/health")
    public ApiResponse<AiGatewayClient.Health> health() { return ApiResponse.success(gateway.health()); }
}
