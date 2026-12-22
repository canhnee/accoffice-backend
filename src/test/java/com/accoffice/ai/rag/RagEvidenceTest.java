package com.accoffice.ai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class RagEvidenceTest {

    @Test
    void shortTextIsReturnedUnchanged() {
        String raw = "Bao cao ngan gon";

        assertEquals(raw, RagEvidence.excerpt(raw, List.of("bao", "cao")));
    }

    @Test
    void retainsVietnameseAccentsAfterLongPrefix() {
        String raw = "x".repeat(1000) + " — Hà Nội, Việt Nam";
        String excerpt = RagEvidence.excerpt(raw, List.of("ha", "noi"));

        assertTrue(excerpt.contains("Hà Nội"));
        assertTrue(excerpt.contains("Việt Nam"));
    }

    @Test
    void excerptNeverExceedsSevenHundredCharacters() {
        String raw = "x".repeat(300) + " dap an quan trong " + "y".repeat(600);
        String excerpt = RagEvidence.excerpt(raw, List.of("dap", "quan"));

        assertTrue(excerpt.length() <= 700);
    }

    @Test
    void prefersTwoDistinctHitsAtEndOverOneEarlyHit() {
        String raw = "alpha " + "x".repeat(700) + " beta " + "gamma";
        String excerpt = RagEvidence.excerpt(raw, List.of("alpha", "beta", "gamma"));

        assertTrue(excerpt.contains("beta"));
        assertTrue(!excerpt.contains("alpha"));
    }

    @Test
    void noMatchesStartsWithOriginalPrefix() {
        String raw = "x".repeat(1200) + " suffix";
        String excerpt = RagEvidence.excerpt(raw, List.of("khong", "ton", "tai"));

        assertEquals(raw.substring(0, 699) + "…", excerpt);
    }
}
