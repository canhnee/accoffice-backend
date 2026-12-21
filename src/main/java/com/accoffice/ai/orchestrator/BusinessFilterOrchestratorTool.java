package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ChatRoute;
import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import com.accoffice.ai.rag.AiKnowledgeService;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Component
public class BusinessFilterOrchestratorTool implements AiTool {
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");
    private final BusinessSnapshotStore snapshotStore;

    public BusinessFilterOrchestratorTool(BusinessSnapshotStore snapshotStore) {
        this.snapshotStore = snapshotStore;
    }

    @Override
    public StepType supportedType() {
        return StepType.FILTER_BUSINESS;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        ctx.emitProgress("BUSINESS_FILTER");
        var filter = ConversationFilterTool.parseBusinessFilter(step.filterText());
        if (filter == null) {
            ctx.halt("Điều kiện lọc chưa rõ ràng. Vui lòng nêu rõ địa chỉ, trạng thái hoạt động hoặc mã lỗi.");
            return;
        }
        if (!filter.unsupportedCriteria().isEmpty()) {
            ctx.halt("Hiện chưa hỗ trợ lọc danh sách doanh nghiệp theo điều kiện: **"
                    + String.join(", ", filter.unsupportedCriteria()) + "**.");
            return;
        }

        List<ConversationFilterTool.BusinessRow> sourceRows;
        String sourceLabel;
        OffsetDateTime lookupTime;
        OffsetDateTime expiresAt = null;
        String scopeLabel;

        // Reuse in-memory chained state from step 1 if available (avoids unnecessary DB roundtrip or re-lookup)
        if (ctx.currentRows() != null) {
            sourceRows = (step.exportScope() == ExportScope.ROOT && ctx.allLookupRows() != null)
                    ? ctx.allLookupRows()
                    : ctx.currentRows();
            sourceLabel = ctx.currentSource();
            lookupTime = ctx.currentLookupTime() == null ? OffsetDateTime.now() : ctx.currentLookupTime();
            scopeLabel = ctx.currentScopeLabel();
        } else {
            boolean onlyRoot = filter.useRootSet() || step.exportScope() == ExportScope.ROOT;
            var snapOpt = snapshotStore.loadLatest(ctx.userId(), ctx.conversationId(), onlyRoot);
            if (snapOpt.isEmpty()) {
                ctx.halt("Chưa có danh sách doanh nghiệp nào được tra trong cuộc trò chuyện này. Bạn hãy gửi danh sách MST (tối đa "
                        + ChatRoute.MAX_BUSINESS_CODES + " mã) trước nhé.");
                return;
            }
            var snap = snapOpt.get();
            if (snap.isExpired()) {
                ctx.halt("Kết quả tra cứu MST trước đó đã hết hạn. Vui lòng gửi lại danh sách MST để tra mới.");
                return;
            }
            sourceRows = snap.rows();
            sourceLabel = snap.source();
            lookupTime = snap.createdAt();
            expiresAt = snap.expiresAt();
            scopeLabel = snap.scopeLabel();
        }

        var okRows = sourceRows.stream().filter(ConversationFilterTool.BusinessRow::ok).toList();
        var errorRows = sourceRows.stream().filter(r -> !r.ok()).toList();
        List<ConversationFilterTool.BusinessRow> matched = new ArrayList<>();
        List<String> missingFields = new ArrayList<>();

        if (filter.onlyErrors()) {
            matched.addAll(errorRows);
        } else {
            for (var r : okRows) {
                boolean missingAddr = filter.hasLocationFilter() && (r.address() == null || r.address().isBlank());
                boolean missingStatus = filter.hasStatusFilter() && (r.status() == null || r.status().isBlank());
                String foldedStatus = AiKnowledgeService.fold(r.status());
                boolean okAddr = !filter.hasLocationFilter()
                        || (!missingAddr
                            && (!filter.hasIncludeLocationFilter() || ConversationFilterTool.matchesAnyLocation(r, filter.includeAddressKeys()))
                            && (!filter.hasExcludeLocationFilter() || !ConversationFilterTool.matchesAnyLocation(r, filter.excludeAddressKeys())));
                boolean okStatus = !filter.hasStatusFilter()
                        || (!missingStatus
                            && (!filter.hasIncludeStatusFilter() || foldedStatus.contains(filter.includeStatusKey()))
                            && (!filter.hasExcludeStatusFilter() || !foldedStatus.contains(filter.excludeStatusKey())));
                if (okAddr && okStatus) {
                    matched.add(r);
                } else if ((filter.hasLocationFilter() && missingAddr && (!filter.hasStatusFilter() || okStatus))
                        || (filter.hasStatusFilter() && missingStatus && (!filter.hasLocationFilter() || okAddr))) {
                    missingFields.add(r.mst());
                }
            }
        }

        List<ConversationFilterTool.BusinessRow> persisted = new ArrayList<>(matched);
        if (!filter.onlyErrors()) {
            persisted.addAll(errorRows);
        }
        UUID nextSnapshotId = snapshotStore.saveSnapshot(
                ctx.userId(),
                ctx.conversationId(),
                "BUSINESS_FILTERED",
                sourceLabel,
                Map.of("scope", "FILTERED", "criteria", filter.describe()),
                persisted,
                expiresAt
        );

        ctx.setCurrentSnapshotId(nextSnapshotId);
        ctx.setCurrentRows(persisted);
        ctx.setCurrentSource(sourceLabel);
        ctx.setCurrentScopeLabel("danh sách đã lọc");
        ctx.setCurrentFilterCriteria(filter.describe());
        ctx.setCurrentLookupTime(lookupTime);

        String timeVn = lookupTime.atZoneSameInstant(ConversationFilterTool.VN_ZONE).format(TS_FMT);
        StringBuilder msg = new StringBuilder();
        msg.append("**Lọc kết quả:** Có **").append(matched.size()).append("/")
                .append(filter.onlyErrors() ? sourceRows.size() : okRows.size())
                .append(filter.onlyErrors() ? " mã lỗi**" : " doanh nghiệp tra thành công**")
                .append(" khớp tiêu chí **").append(filter.describe()).append("** (từ ").append(scopeLabel).append(").\n");
        if (!missingFields.isEmpty()) {
            msg.append("- Thiếu dữ liệu (").append(missingFields.size()).append("): ").append(String.join(", ", missingFields)).append("\n");
        }
        if (!filter.onlyErrors() && !errorRows.isEmpty()) {
            msg.append("- Lưu ý mã lỗi tra cứu: ").append(errorRows.size()).append(" mã.\n");
        }
        msg.append("- Nguồn: ").append(sourceLabel).append(" · Thời điểm: ").append(timeVn).append(" (giờ Việt Nam).");
        ctx.addMessage(msg.toString().strip());

        if (matched.isEmpty()) {
            ctx.halt("Không có doanh nghiệp nào khớp tiêu chí **" + filter.describe() + "** nên chưa tạo yêu cầu xuất file.");
        }
    }
}
