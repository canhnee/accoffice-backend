package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** No model-selected arguments or follow-up inheritance across independent clauses. */
final class LocalReadPlan {
    private static final Pattern SEPARATOR = Pattern.compile(
            "(?iu)\\s*(?:;|\\b(?:rồi|roi|sau đó|sau do)\\b)\\s*");
    private static final Pattern ACTION = Pattern.compile(
            "\\b(xoa|gui|luu vao|chinh sua|cap nhat|xuat|tai ve|tao file|phat hanh|nop ho so)\\b");

    private static final Pattern AND = Pattern.compile("(?iu)\\s+(?:và|va|đồng thời|dong thoi)\\s+");
    private static final Pattern FILE_HINT = Pattern.compile("\\b(luu tru|tep|file|kho rieng|kho ca nhan|kho cua toi)\\b");
    private static final Pattern USAGE_HINT = Pattern.compile("\\b(ai|luot|quota|token|han muc|ocr)\\b");
    private static final Pattern PRIVATE = Pattern.compile("\\b(mst|cccd|ma so thue|can cuoc|so tai khoan|email|dien thoai)\\b|\\d");

    record Step(ChatRoute.Kind kind, String question) {
        String plannerText() {
            // Only the ambiguous clause needs language understanding. Do not disclose amounts or filters.
            return switch (kind) {
                case MY_USAGE -> "Kiểm tra hạn mức AI";
                case PERSONAL_FILES -> "Đếm tệp cá nhân";
                case VAT -> "Tính VAT";
                default -> question.replaceAll("\\s+", " ").strip();
            };
        }
    }

    private LocalReadPlan() {}

    static Optional<ChatRoute> parse(AiChatService.Send input) {
        if (input.mode() != AiChatService.Mode.AUTO || !ChatRoute.canContinue(input.content())) return Optional.empty();
        String[] parts = SEPARATOR.split(input.content());
        boolean soft = parts.length == 1;
        if (soft) parts = AND.split(input.content());
        if (parts.length < 2) return Optional.empty();
        var steps = new ArrayList<Step>();
        boolean unsupported = false;
        for (String part : parts) {
            String q = AiKnowledgeService.fold(part);
            if (q.isBlank()) continue;
            if (steps.size() == 3) { unsupported = true; break; }
            var clause = new AiChatService.Send(input.conversationId(), input.requestId(), part, false, input.mode());
            var kind = ChatRoute.choose(clause, "").kind();
            switch (kind) {
                case MY_USAGE, PERSONAL_FILES, VAT, USAGE_SCOPE, FILE_SCOPE -> steps.add(new Step(kind, part));
                case CHAT -> {
                    if (hint(q) != null && !PRIVATE.matcher(q).find() && !part.contains("@") && part.length() <= 240)
                        steps.add(new Step(kind, part));
                    else unsupported = true;
                }
                default -> unsupported = true;
            }
        }
        // "Word và PDF" and "8% và 10%" can describe one operation.
        if (steps.isEmpty() || (steps.size() == 1 && (!unsupported || soft))) return Optional.empty();
        if (unsupported || ACTION.matcher(AiKnowledgeService.fold(input.content())).find())
            return Optional.of(ChatRoute.of(ChatRoute.Kind.LOCAL_PLAN));
        if (needsPlanner(steps) && steps.stream().anyMatch(s -> s.kind()==ChatRoute.Kind.FILE_SCOPE || s.kind()==ChatRoute.Kind.USAGE_SCOPE))
            return Optional.of(ChatRoute.of(ChatRoute.Kind.LOCAL_PLAN));
        return Optional.of(plan(steps));
    }

    private static ChatRoute.Kind hint(String q) {
        boolean files = FILE_HINT.matcher(q).find();
        boolean usage = USAGE_HINT.matcher(q).find();
        if (files == usage) return null;
        return files ? ChatRoute.Kind.PERSONAL_FILES : ChatRoute.Kind.MY_USAGE;
    }

    static boolean needsPlanner(List<Step> steps) {
        return steps.stream().anyMatch(s -> s.kind() == ChatRoute.Kind.CHAT);
    }

    static ChatRoute validate(List<Step> proposed, String names) {
        var reject = ChatRoute.of(ChatRoute.Kind.LOCAL_PLAN);
        String[] ids = names.split(",", -1);
        if (ids.length != proposed.size() || ids.length < 2 || ids.length > 3) return reject;
        var steps = new ArrayList<Step>();
        for (int i=0; i<ids.length; i++) {
            Step step = proposed.get(i);
            String q = AiKnowledgeService.fold(step.question());
            var expected = step.kind()==ChatRoute.Kind.CHAT ? hint(q) : step.kind();
            if (expected == null || !expected.name().equalsIgnoreCase(ids[i])) return reject;
            var checked = switch (expected) {
                case PERSONAL_FILES -> ChatRoute.personalScope(q).kind();
                case MY_USAGE -> ChatRoute.usageScope(step.question()).kind();
                case VAT -> ChatRoute.Kind.VAT;
                default -> null;
            };
            if (checked != expected) return reject;
            steps.add(new Step(checked, step.question()));
        }
        return plan(steps);
    }

    private static ChatRoute plan(List<Step> steps) {
        return new ChatRoute(ChatRoute.Kind.LOCAL_PLAN, "", List.of(), null, List.copyOf(steps));
    }
}
