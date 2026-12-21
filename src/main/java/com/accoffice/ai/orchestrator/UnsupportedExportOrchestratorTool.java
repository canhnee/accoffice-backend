package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import org.springframework.stereotype.Component;

@Component
public class UnsupportedExportOrchestratorTool implements AiTool {
    @Override
    public StepType supportedType() {
        return StepType.UNSUPPORTED_EXPORT_FORMAT;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        String label = "DOCX".equalsIgnoreCase(step.exportFormat()) ? "Word (.docx)" : "PDF (.pdf)";
        ctx.halt("Hiện hệ thống mới hỗ trợ xuất **Excel (.xlsx)** theo lộ trình Đợt 3 (D3.1). Xuất **"
                + label + "** sẽ được bổ sung khi có mẫu được duyệt.");
    }
}
