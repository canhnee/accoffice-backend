package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ChatRoute;
import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.tax.BusinessLookup;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.*;

@Component
public class BusinessLookupOrchestratorTool implements AiTool {
    private final BusinessLookup businessLookup;
    private final BusinessSnapshotStore snapshotStore;

    public BusinessLookupOrchestratorTool(BusinessLookup businessLookup, BusinessSnapshotStore snapshotStore) {
        this.businessLookup = businessLookup;
        this.snapshotStore = snapshotStore;
    }

    @Override
    public StepType supportedType() {
        return StepType.LOOKUP_BUSINESS;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        List<String> codes = step.codes();
        if (codes == null || codes.isEmpty()) {
            ctx.halt("Bạn chưa cung cấp mã số thuế doanh nghiệp cần tra cứu.");
            return;
        }
        if (codes.size() > ChatRoute.MAX_BUSINESS_CODES) {
            ctx.halt("Vui lòng chia danh sách thành từng nhóm tối đa " + ChatRoute.MAX_BUSINESS_CODES + " MST doanh nghiệp mỗi tin.");
            return;
        }
        ctx.emitProgress("BUSINESS");

        List<ConversationFilterTool.BusinessRow> rows = new ArrayList<>(codes.size());
        long okCount = 0;
        long errCount = 0;
        for (String mst : codes) {
            if (ctx.isStopped()) return;
            if (ctx.isTimedOut()) {
                ctx.halt("Quá thời gian tra cứu MST. Đã dừng ở " + rows.size() + "/" + codes.size() + " mã.");
                break;
            }
            try {
                var biz = businessLookup.lookup(mst, ctx.userId());
                String source = "cache".equals(biz.source()) ? "VietQR (bộ nhớ đệm trong 24 giờ)" : "VietQR (trực tiếp)";
                rows.add(new ConversationFilterTool.BusinessRow(
                        biz.mst(), biz.name(), biz.address(), biz.status(), source, true, ""));
                okCount++;
            } catch (BusinessException ex) {
                rows.add(new ConversationFilterTool.BusinessRow(
                        mst, "", "", "", "VietQR", false, ex.getMessage()));
                errCount++;
            }
        }

        if (rows.isEmpty()) {
            ctx.halt("Không tra cứu được dữ liệu MST nào.");
            return;
        }

        OffsetDateTime now = OffsetDateTime.now();
        UUID snapshotId = snapshotStore.saveSnapshot(
                ctx.userId(),
                ctx.conversationId(),
                "BUSINESS_LOOKUP",
                "VietQR / bộ nhớ đệm 24 giờ",
                Map.of("scope", "ROOT", "label", "danh sách gốc"),
                rows,
                null
        );

        ctx.setCurrentSnapshotId(snapshotId);
        ctx.setAllLookupRows(rows);
        ctx.setCurrentRows(rows);
        ctx.setCurrentSource("VietQR / bộ nhớ đệm 24 giờ");
        ctx.setCurrentScopeLabel("danh sách gốc");
        ctx.setCurrentFilterCriteria("");
        ctx.setCurrentLookupTime(now);

        StringBuilder msg = new StringBuilder();
        msg.append("**Bước 1 · Tra cứu MST doanh nghiệp:** Đã tra **").append(okCount).append("/").append(rows.size()).append(" mã thành công**");
        if (errCount > 0) msg.append(", **").append(errCount).append(" mã lỗi**");
        msg.append(".\n");
        for (var r : rows) {
            if (r.ok()) {
                msg.append("- **").append(r.mst()).append("** · ").append(r.name())
                        .append(" — ").append(r.address().isBlank() ? "Chưa có địa chỉ" : r.address()).append("\n");
            } else {
                msg.append("- **").append(r.mst()).append("** — Lỗi: ").append(r.error()).append("\n");
            }
        }
        ctx.addMessage(msg.toString().strip());
    }
}
