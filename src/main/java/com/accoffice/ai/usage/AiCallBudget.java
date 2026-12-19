package com.accoffice.ai.usage;

import java.time.LocalDate;
import java.util.UUID;

public interface AiCallBudget {
    record Reservation(UUID id, long amount, LocalDate day) {}

    Reservation reserve(long estimatedInputTokens, long maxOutputTokens);

    void reconcile(Reservation reservation, long promptTokens, long completionTokens, boolean usageKnown);

    // Retain the injected Spring proxy so each callback has its own transaction.
    static AiCallBudget forRequest(AiUsageService usage, long userId, UUID requestId) {
        return new AiCallBudget() {
            @Override
            public Reservation reserve(long estimatedInputTokens, long maxOutputTokens) {
                return usage.reserveModelCall(userId, requestId, estimatedInputTokens, maxOutputTokens);
            }

            @Override
            public void reconcile(Reservation reservation, long prompt, long completion, boolean known) {
                usage.reconcileModelCall(userId, requestId, reservation, prompt, completion, known);
            }
        };
    }
}
