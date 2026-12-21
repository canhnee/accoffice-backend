package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.export.AiExportService;
import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Component
public class ExportPrepareOrchestratorTool implements AiTool {
    private final BusinessSnapshotStore snapshotStore;
    private final AiExportService exportService;

    public ExportPrepareOrchestratorTool(BusinessSnapshotStore snapshotStore, AiExportService exportService) {
        this.snapshotStore = snapshotStore;
        this.exportService = exportService;
    }

    @Override
    public StepType supportedType() {
        return StepType.PREPARE_EXPORT;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        ctx.emitProgress("EXPORT_PREPARE");
        String format = (step.exportFormat() == null || step.exportFormat().isBlank()) ? "XLSX" : step.exportFormat();
        if (!exportService.supportsFormat(format)) {
            ctx.halt("Hiện hệ thống mới hỗ trợ xuất **Excel (.xlsx)**. Định dạng " + format + " sẽ được bổ sung khi mẫu được duyệt.");
            return;
        }

        UUID snapshotId;
        List<ConversationFilterTool.BusinessRow> candidateRows;
        String sourceLabel;
        String scopeLabel;
        String filterCriteria;
        OffsetDateTime lookupTime;

        if (ctx.currentRows() != null) {
            if (step.exportScope() == ExportScope.ROOT && ctx.allLookupRows() != null) {
                candidateRows = ctx.allLookupRows();
                scopeLabel = "danh sách gốc";
                filterCriteria = "";
            } else {
                candidateRows = ctx.currentRows();
                scopeLabel = ctx.currentScopeLabel();
                filterCriteria = ctx.currentFilterCriteria();
            }
            snapshotId = ctx.currentSnapshotId();
            sourceLabel = ctx.currentSource();
            lookupTime = ctx.currentLookupTime();
        } else {
            boolean onlyRoot = step.exportScope() == ExportScope.ROOT;
            var snapOpt = snapshotStore.loadLatest(ctx.userId(), ctx.conversationId(), onlyRoot);
            if (snapOpt.isEmpty()) {
                if (onlyRoot) {
                    ctx.halt("Chưa có danh sách gốc MST nào trong cuộc trò chuyện này để xuất Excel.");
                } else {
                    ctx.halt("Chưa có kết quả tra cứu MST nào trong cuộc trò chuyện này để xuất Excel. Bạn vui lòng tra cứu danh sách MST trước nhé.");
                }
                return;
            }
            var snap = snapOpt.get();
            if (snap.isExpired()) {
                ctx.halt("Kết quả tra cứu MST trước đó đã hết hạn. Bạn vui lòng tra cứu lại trước khi xuất file Excel.");
                return;
            }
            if (step.exportScope() == ExportScope.FILTERED && !snap.isFiltered()) {
                ctx.halt("Chưa có danh sách đã lọc nào trong cuộc trò chuyện này. Bạn muốn lọc theo điều kiện nào trước, hay xuất toàn bộ danh sách gốc?");
                return;
            }
            snapshotId = snap.id();
            candidateRows = snap.rows();
            sourceLabel = snap.source();
            scopeLabel = snap.scopeLabel();
            filterCriteria = snapshotStore.extractFilterCriteria(snap);
            lookupTime = snap.createdAt();
        }

        // For filtered exports, export only the matched (ok) rows, while transparently reporting error count.
        // For root exports, export all rows (including error status notes) so user sees full lookup result.
        boolean isFiltered = "danh sách đã lọc".equals(scopeLabel);
        int errorRowCount = (int) candidateRows.stream().filter(r -> !r.ok()).count();
        List<ConversationFilterTool.BusinessRow> rowsToExport = isFiltered
                ? candidateRows.stream().filter(ConversationFilterTool.BusinessRow::ok).toList()
                : candidateRows;

        if (rowsToExport.isEmpty()) {
            ctx.halt("Không có doanh nghiệp hợp lệ nào trong **" + scopeLabel + "** để xuất Excel"
                    + (errorRowCount > 0 ? " (có " + errorRowCount + " mã tra cứu lỗi)." : "."));
            return;
        }

        var preview = exportService.createBusinessExportPreview(
                ctx.userId(),
                ctx.conversationId(),
                ctx.assistantMessageId(),
                snapshotId,
                format,
                scopeLabel,
                filterCriteria,
                sourceLabel,
                lookupTime,
                rowsToExport,
                errorRowCount
        );
        ctx.setExportPreview(preview);

        StringBuilder msg = new StringBuilder();
        msg.append("**Xem trước file xuất Excel (.xlsx)** — Vui lòng kiểm tra và bấm **Xác nhận** để tạo file:\n")
                .append("- Phạm vi: **").append(preview.scopeLabel()).append("**\n")
                .append("- Số dòng xuất: **").append(preview.rowCount()).append(" dòng**\n")
                .append("- Cột dữ liệu: ").append(String.join(", ", preview.columns())).append("\n");
        if (!preview.filterCriteria().isBlank()) {
            msg.append("- Điều kiện lọc: ").append(preview.filterCriteria()).append("\n");
        }
        if (preview.errorRowCount() > 0) {
            msg.append("- Bản ghi lỗi tra cứu (tách riêng, không tính vào kết quả lọc): **").append(preview.errorRowCount()).append(" mã**\n");
        }
        msg.append("- Nguồn: ").append(preview.sourceLabel()).append(" · Thời điểm tra cứu: ").append(preview.lookupTimeLabel()).append("\n")
                .append("- File tạm sẽ tự động hết hạn sau 1 giờ và không tự lưu vào kho cá nhân hay kho chung.");
        ctx.addMessage(msg.toString().strip());
    }
}
