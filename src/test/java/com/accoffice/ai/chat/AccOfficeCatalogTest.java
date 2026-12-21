package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AccOfficeCatalogTest {

    @Test
    void navigatesImplementedFeatureForStandardUser() {
        String reply = AccOfficeCatalog.renderMatches("Gộp file PDF vào đâu?", false, List.of());
        assertTrue(reply.contains("SIGN-003"));
        assertTrue(reply.contains("(/signing)"));
    }

    @Test
    void hidesAdminRoutesFromStandardUserAndExposesToAdmin() {
        String userReply = AccOfficeCatalog.renderMatches("Tải tệp lên kho chung ở đâu?", false, List.of());
        assertFalse(userReply.contains("/library?tool=upload"));
        assertFalse(userReply.contains("/admin"));
        assertTrue(userReply.contains("Quản trị viên"));

        String adminReply = AccOfficeCatalog.renderMatches("Tải tệp lên kho chung ở đâu?", true, List.of());
        assertTrue(adminReply.contains("LIB-002"));
        assertTrue(adminReply.contains("(/library?tool=upload)"));
    }

    @Test
    void marksUnimplementedFeaturesWithoutInventingLinks() {
        String reply = AccOfficeCatalog.renderMatches("Chức năng ký số USB Token ở đâu?", true, List.of());
        assertTrue(reply.contains("SIGN-002"));
        assertTrue(reply.contains("chưa được triển khai"));
        assertFalse(reply.contains("](/"));
    }

    @Test
    void disambiguatesMultipleMatchingFeaturesAndResolvesChoice() {
        String reply = AccOfficeCatalog.renderMatches("Biểu mẫu ở đâu?", true, List.of());
        assertTrue(reply.contains("1. **"));
        assertTrue(reply.contains("2. **"));
        var chosen = AccOfficeCatalog.resolveChoice("1", reply);
        assertTrue(chosen.isPresent());
    }
}
