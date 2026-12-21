package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.*;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Extensible multi-step Tool Orchestrator (Wave 3 · AI-002).
 * Enforces:
 * - Hard maximum number of steps per turn ({@link #MAX_STEPS})
 * - Plan execution timeout ({@link #PLAN_TIMEOUT_MS})
 * - Stop/cancellation check between every step
 * - Structured state handoff between steps (never re-looks up valid data unnecessarily)
 * - Clean plugin architecture via {@link AiTool} Spring beans
 */
@Service
public class AiToolOrchestrator {
    public static final int MAX_STEPS = 4;
    public static final long PLAN_TIMEOUT_MS = 30_000L;

    private final Map<StepType, AiTool> tools;

    public AiToolOrchestrator(List<AiTool> toolBeans) {
        Map<StepType, AiTool> map = new EnumMap<>(StepType.class);
        for (AiTool tool : toolBeans) {
            map.put(tool.supportedType(), tool);
        }
        this.tools = Collections.unmodifiableMap(map);
    }

    public boolean canHandle(String question) {
        return AiToolIntentParser.parse(question).isPresent();
    }

    public OrchestratorResult executeIfApplicable(
            long userId,
            UUID conversationId,
            UUID assistantMessageId,
            String question,
            AtomicBoolean stopped,
            ProgressListener progress
    ) {
        var planOpt = AiToolIntentParser.parse(question);
        if (planOpt.isEmpty()) {
            return OrchestratorResult.notHandled();
        }
        return executePlan(planOpt.get(), userId, conversationId, assistantMessageId, stopped, progress);
    }

    public OrchestratorResult executePlan(
            ToolPlan plan,
            long userId,
            UUID conversationId,
            UUID assistantMessageId,
            AtomicBoolean stopped,
            ProgressListener progress
    ) {
        List<ToolStep> steps = plan.steps();
        if (steps == null || steps.isEmpty()) {
            return OrchestratorResult.notHandled();
        }
        if (steps.size() > MAX_STEPS) {
            return new OrchestratorResult(
                    true,
                    "Yêu cầu vượt quá số bước xử lý tối đa cho phép (" + MAX_STEPS + " bước). Vui lòng chia nhỏ yêu cầu.",
                    null,
                    true
            );
        }

        ExecutionContext ctx = new ExecutionContext(userId, conversationId, assistantMessageId, stopped, progress, PLAN_TIMEOUT_MS);
        for (ToolStep step : steps) {
            if (ctx.isStopped()) {
                break;
            }
            if (ctx.isTimedOut()) {
                ctx.halt("Quá thời gian xử lý chuỗi công cụ (" + (PLAN_TIMEOUT_MS / 1000) + " giây). Các bước đã hoàn tất trước đó vẫn được giữ nguyên.");
                break;
            }
            AiTool tool = tools.get(step.type());
            if (tool == null) {
                ctx.halt("Công cụ **" + step.type() + "** chưa được cài đặt trong hệ thống.");
                break;
            }
            tool.execute(step, ctx);
            if (ctx.isHalted()) {
                break;
            }
        }

        String combined = String.join("\n\n---\n\n", ctx.stepMessages()).strip();
        return new OrchestratorResult(true, combined, ctx.exportPreview(), true);
    }
}
