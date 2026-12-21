package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.export.AiExportService;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Core contracts for AccOffice's extensible multi-step tool orchestrator (Wave 3 · AI-002).
 * Future workflows (Word/PDF export, report generation, chained lookups) implement {@link AiTool}
 * and register as Spring beans without modifying {@code AiChatService}.
 */
public final class OrchestratorContracts {
    private OrchestratorContracts() {}

    public enum StepType {
        LOOKUP_BUSINESS,
        FILTER_BUSINESS,
        PREPARE_EXPORT,
        UNSUPPORTED_EXPORT_FORMAT,
        UNSUPPORTED_DATA_SOURCE,
        CLARIFY_REQUEST
    }

    public enum ExportScope {
        AUTO,
        ROOT,
        FILTERED
    }

    public record ToolStep(
            StepType type,
            List<String> codes,
            String filterText,
            String exportFormat,
            ExportScope exportScope,
            String rawSegment
    ) {
        public static ToolStep lookupBusiness(List<String> codes, String raw) {
            return new ToolStep(StepType.LOOKUP_BUSINESS, List.copyOf(codes), "", "", ExportScope.AUTO, raw);
        }
        public static ToolStep filterBusiness(String filterText, ExportScope scope, String raw) {
            return new ToolStep(StepType.FILTER_BUSINESS, List.of(), filterText, "", scope, raw);
        }
        public static ToolStep prepareExport(String format, ExportScope scope, String raw) {
            return new ToolStep(StepType.PREPARE_EXPORT, List.of(), "", format, scope, raw);
        }
        public static ToolStep unsupportedExport(String format, String raw) {
            return new ToolStep(StepType.UNSUPPORTED_EXPORT_FORMAT, List.of(), "", format, ExportScope.AUTO, raw);
        }
        public static ToolStep unsupportedDataSource(String reason, String raw) {
            return new ToolStep(StepType.UNSUPPORTED_DATA_SOURCE, List.of(), reason, "", ExportScope.AUTO, raw);
        }
        public static ToolStep clarify(String question, String raw) {
            return new ToolStep(StepType.CLARIFY_REQUEST, List.of(), question, "", ExportScope.AUTO, raw);
        }
    }

    public record ToolPlan(List<ToolStep> steps, String summary) {}

    public interface ProgressListener {
        void onStep(String routeKind);
    }

    public static final class ExecutionContext {
        private final long userId;
        private final UUID conversationId;
        private final UUID assistantMessageId;
        private final AtomicBoolean stopped;
        private final ProgressListener progress;
        private final long deadlineNanos;

        // Shared mutable state passed between chained steps in a single turn
        private UUID currentSnapshotId;
        private List<ConversationFilterTool.BusinessRow> currentRows;
        private List<ConversationFilterTool.BusinessRow> allLookupRows;
        private String currentSource = "VietQR / bộ nhớ đệm 24 giờ";
        private String currentScopeLabel = "danh sách gốc";
        private String currentFilterCriteria = "";
        private OffsetDateTime currentLookupTime;
        private AiExportService.ExportSummary exportPreview;
        private final List<String> stepMessages = new ArrayList<>();
        private boolean halted;

        public ExecutionContext(long userId, UUID conversationId, UUID assistantMessageId,
                                AtomicBoolean stopped, ProgressListener progress, long timeoutMillis) {
            this.userId = userId;
            this.conversationId = conversationId;
            this.assistantMessageId = assistantMessageId;
            this.stopped = stopped;
            this.progress = progress;
            this.deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L;
        }

        public long userId() { return userId; }
        public UUID conversationId() { return conversationId; }
        public UUID assistantMessageId() { return assistantMessageId; }
        public boolean isStopped() { return stopped != null && stopped.get(); }
        public boolean isTimedOut() { return System.nanoTime() > deadlineNanos; }
        public void emitProgress(String routeKind) { if (progress != null) progress.onStep(routeKind); }

        public UUID currentSnapshotId() { return currentSnapshotId; }
        public void setCurrentSnapshotId(UUID id) { this.currentSnapshotId = id; }
        public List<ConversationFilterTool.BusinessRow> currentRows() { return currentRows; }
        public void setCurrentRows(List<ConversationFilterTool.BusinessRow> rows) { this.currentRows = rows; }
        public List<ConversationFilterTool.BusinessRow> allLookupRows() { return allLookupRows; }
        public void setAllLookupRows(List<ConversationFilterTool.BusinessRow> rows) { this.allLookupRows = rows; }
        public String currentSource() { return currentSource; }
        public void setCurrentSource(String source) { this.currentSource = source; }
        public String currentScopeLabel() { return currentScopeLabel; }
        public void setCurrentScopeLabel(String label) { this.currentScopeLabel = label; }
        public String currentFilterCriteria() { return currentFilterCriteria; }
        public void setCurrentFilterCriteria(String criteria) { this.currentFilterCriteria = criteria; }
        public OffsetDateTime currentLookupTime() { return currentLookupTime; }
        public void setCurrentLookupTime(OffsetDateTime time) { this.currentLookupTime = time; }
        public AiExportService.ExportSummary exportPreview() { return exportPreview; }
        public void setExportPreview(AiExportService.ExportSummary preview) { this.exportPreview = preview; }
        public List<String> stepMessages() { return stepMessages; }
        public void addMessage(String msg) { if (msg != null && !msg.isBlank()) stepMessages.add(msg); }
        public boolean isHalted() { return halted; }
        public void halt(String reason) { this.halted = true; addMessage(reason); }
    }

    public record OrchestratorResult(
            boolean handled,
            String markdown,
            AiExportService.ExportSummary exportPreview,
            boolean localOnly
    ) {
        public static OrchestratorResult notHandled() {
            return new OrchestratorResult(false, "", null, false);
        }
    }

    /** Pluggable tool contract. */
    public interface AiTool {
        StepType supportedType();
        void execute(ToolStep step, ExecutionContext context);
    }
}
