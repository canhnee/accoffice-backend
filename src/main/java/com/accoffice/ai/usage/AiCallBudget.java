package com.accoffice.ai.usage;

import java.time.LocalDate;
import java.util.UUID;

public interface AiCallBudget {
    record Reservation(UUID id, long amount, LocalDate day) {}

    Reservation reserve(long estimatedInputTokens, long maxOutputTokens);

    void reconcile(Reservation reservation, long promptTokens, long completionTokens, boolean usageKnown);
}
