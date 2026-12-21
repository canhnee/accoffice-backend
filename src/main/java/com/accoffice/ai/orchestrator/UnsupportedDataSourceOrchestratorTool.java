package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import org.springframework.stereotype.Component;

@Component
public class UnsupportedDataSourceOrchestratorTool implements AiTool {
    @Override
    public StepType supportedType() {
        return StepType.UNSUPPORTED_DATA_SOURCE;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        ctx.halt(step.filterText() == null || step.filterText().isBlank()
                ? "Nguồn dữ liệu này hiện chưa được hỗ trợ xuất file. Hệ thống không tự ý dùng dữ liệu doanh nghiệp cũ hoặc gửi dữ liệu cá nhân sang VietQR."
                : step.filterText());
    }
}
