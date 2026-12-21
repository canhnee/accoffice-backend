package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import org.springframework.stereotype.Component;

@Component
public class ClarifyRequestOrchestratorTool implements AiTool {
    @Override
    public StepType supportedType() {
        return StepType.CLARIFY_REQUEST;
    }

    @Override
    public void execute(ToolStep step, ExecutionContext ctx) {
        ctx.halt(step.filterText() == null || step.filterText().isBlank()
                ? "Chưa xác định rõ điều kiện lọc dữ liệu cần xuất. Bạn vui lòng nêu rõ điều kiện lọc (ví dụ: địa chỉ tỉnh/thành phố, trạng thái hoạt động, mã lỗi) trước khi tạo file Excel."
                : step.filterText());
    }
}
