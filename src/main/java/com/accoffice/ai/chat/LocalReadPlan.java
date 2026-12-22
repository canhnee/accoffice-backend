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

    record Step(ChatRoute.Kind kind, String question) {}

    private LocalReadPlan() {}

    static Optional<ChatRoute> parse(AiChatService.Send input) {
        if (input.mode() != AiChatService.Mode.AUTO) return Optional.empty();
        String[] parts = SEPARATOR.split(input.content());
        if (parts.length < 2) return Optional.empty();
        var steps = new ArrayList<Step>();
        boolean unsupported = false;
        for (String part : parts) {
            if (AiKnowledgeService.fold(part).isBlank()) continue;
            if (steps.size() == 3) { unsupported = true; break; }
            var clause = new AiChatService.Send(input.conversationId(), input.requestId(), part, false, input.mode());
            var kind = ChatRoute.choose(clause, "").kind();
            switch (kind) {
                case MY_USAGE, PERSONAL_FILES, VAT, USAGE_SCOPE, FILE_SCOPE -> steps.add(new Step(kind, part));
                default -> unsupported = true;
            }
        }
        if (steps.isEmpty() || (steps.size() == 1 && !unsupported)) return Optional.empty();
        if (unsupported || ACTION.matcher(AiKnowledgeService.fold(input.content())).find())
            return Optional.of(ChatRoute.of(ChatRoute.Kind.LOCAL_PLAN));
        return Optional.of(new ChatRoute(ChatRoute.Kind.LOCAL_PLAN, "", List.of(), null, List.copyOf(steps)));
    }
}
