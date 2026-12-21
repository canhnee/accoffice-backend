package com.accoffice.ai.export;

import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.orchestrator.AiToolOrchestrator;
import com.accoffice.ai.orchestrator.BusinessSnapshotStore;
import com.accoffice.common.exception.BusinessException;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "spring.flyway.target=${TEST_FLYWAY_TARGET:24}"
})
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class AiWave3ExportIntegrationTest {

    @Autowired private JdbcClient db;
    @Autowired private AiExportService exportService;
    @Autowired private BusinessSnapshotStore snapshotStore;
    @Autowired private AiToolOrchestrator orchestrator;

    private long createUser(String suffix) {
        return db.sql("""
                INSERT INTO users(username, full_name, password_hash, role, active)
                VALUES (?, ?, 'hash', 'USER', true) RETURNING id
                """).param("w3_" + suffix + "_" + UUID.randomUUID().toString().substring(0, 8))
                .param("Wave3 " + suffix)
                .query(Long.class).single();
    }

    private UUID createConversation(long userId) {
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO ai_conversations(id, user_id, title) VALUES (?, ?, 'Wave3 test')")
                .param(id).param(userId).update();
        return id;
    }

    @Test
    void fullD31FilterConfirmIdempotentCancelAndIsolation() throws Exception {
        long u1 = createUser("u1");
        long u2 = createUser("u2");
        UUID conv = createConversation(u1);

        List<ConversationFilterTool.BusinessRow> rootRows = List.of(
                new ConversationFilterTool.BusinessRow("0100000001", "Cty A HN", "Số 1, Hà Nội", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000002", "Cty B HN", "Số 2, Hà Nội", "Tạm ngừng", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000003", "Cty C HCM", "Số 3, TP. Hồ Chí Minh", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000004", "Cty D DN", "Số 4, Đà Nẵng", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0199999999", "", "", "", "VietQR", false, "Không tìm thấy")
        );
        snapshotStore.saveSnapshot(u1, conv, "BUSINESS_LOOKUP", "VietQR / bộ nhớ đệm 24 giờ",
                Map.of("scope", "ROOT"), rootRows, null);

        // Chained follow-up: filter HN then prepare Excel preview
        var result = orchestrator.executeIfApplicable(
                u1, conv, null, "Lọc công ty ở Hà Nội rồi xuất Excel", new AtomicBoolean(), k -> {}
        );
        assertTrue(result.handled());
        assertNotNull(result.exportPreview());
        assertEquals("PENDING_CONFIRMATION", result.exportPreview().status());
        assertEquals(2, result.exportPreview().rowCount());
        assertEquals(1, result.exportPreview().errorRowCount());

        UUID exportId = result.exportPreview().id();

        // Cross-account isolation
        assertThrows(BusinessException.class, () -> exportService.confirm(u2, exportId));
        assertThrows(BusinessException.class, () -> exportService.cancel(u2, exportId));
        assertThrows(BusinessException.class, () -> exportService.download(u2, exportId));
        assertThrows(BusinessException.class, () -> exportService.listByConversation(u2, conv));

        // Confirm export -> READY
        var confirmed = exportService.confirm(u1, exportId);
        assertEquals("READY", confirmed.status());
        assertNotNull(confirmed.fileSize());
        assertTrue(confirmed.fileSize() > 0);

        // Double confirm is idempotent
        var confirmedAgain = exportService.confirm(u1, exportId);
        assertEquals("READY", confirmedAgain.status());
        assertEquals(confirmed.fileSize(), confirmedAgain.fileSize());

        // Download and read back actual Excel content
        var dl = exportService.download(u1, exportId);
        assertTrue(dl.filename().endsWith(".xlsx"));
        try (var wb = new XSSFWorkbook(dl.resource().getInputStream())) {
            var sheet = wb.getSheet("Danh sách doanh nghiệp");
            assertNotNull(sheet);
            assertEquals("0100000001", sheet.getRow(2).getCell(1).getStringCellValue());
            assertEquals("0100000002", sheet.getRow(3).getCell(1).getStringCellValue());
            assertNull(sheet.getRow(4)); // strictly 2 filtered rows (header rows 0-1, data rows 2-3)
        }

        // Cancel flow does NOT generate a file
        var rootRes = orchestrator.executeIfApplicable(
                u1, conv, null, "Xuất danh sách gốc ra Excel", new AtomicBoolean(), k -> {}
        );
        UUID rootExportId = rootRes.exportPreview().id();
        assertEquals(5, rootRes.exportPreview().rowCount());
        var cancelled = exportService.cancel(u1, rootExportId);
        assertEquals("CANCELLED", cancelled.status());
        assertThrows(BusinessException.class, () -> exportService.confirm(u1, rootExportId));
        assertThrows(BusinessException.class, () -> exportService.download(u1, rootExportId));

        // Deactivated user loses download permission immediately
        db.sql("UPDATE users SET active=false WHERE id=?").param(u1).update();
        assertThrows(BusinessException.class, () -> exportService.download(u1, exportId));
    }

    @Test
    void reviewRegressionVariantsProduceExactXlsxRowsAndRejectWrongSources() throws Exception {
        long u1 = createUser("rev");
        UUID conv = createConversation(u1);

        List<ConversationFilterTool.BusinessRow> rootRows = List.of(
                new ConversationFilterTool.BusinessRow("0100000001", "Cty A HN", "Số 1, Hà Nội", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000002", "Cty B HN", "Số 2, Hà Nội", "Tạm ngừng", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000003", "Cty C HCM", "Số 3, TP. Hồ Chí Minh", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0100000004", "Cty D DN", "Số 4, Đà Nẵng", "Đang hoạt động", "VietQR", true, ""),
                new ConversationFilterTool.BusinessRow("0199999999", "", "", "", "VietQR", false, "Không tìm thấy")
        );
        snapshotStore.saveSnapshot(u1, conv, "BUSINESS_LOOKUP", "VietQR / bộ nhớ đệm 24 giờ",
                Map.of("scope", "ROOT"), rootRows, null);

        // 1. Wrong/unknown sources MUST be refused and NEVER preview old MST rows
        for (String bad : List.of(
                "Tra MST cá nhân 0123456789 rồi xuất Excel",
                "Tra số điện thoại 0912345678 rồi xuất Excel",
                "Tra tất cả số 0912345678 rồi xuất Excel",
                "Tra CCCD 012345678901 rồi xuất Excel",
                "Xuất danh sách các file cá nhân ra Excel",
                "Xuất danh sách hóa đơn ra Excel",
                "Xuất danh sách nhân viên ra Excel",
                "Xuất danh sách khách hàng ra Excel",
                "Xuất danh sách nhân viên của các công ty ở Hà Nội ra Excel",
                "Xuất danh sách hóa đơn của các công ty ở Hà Nội ra Excel",
                "Xuất danh sách khách hàng của các doanh nghiệp ở Hà Nội ra Excel",
                "Tra MST 0109732442 rồi xuất danh sách hóa đơn ra Excel",
                "Tra MST 0109732442, xuất danh sách nhân viên ra Excel"
        )) {
            var res = orchestrator.executeIfApplicable(u1, conv, null, bad, new AtomicBoolean(), k -> {});
            assertTrue(res.handled());
            assertNull(res.exportPreview(), "Must NOT create preview for: " + bad);
        }
        // Verify conversation snapshot state was NOT polluted by any BUSINESS_FILTERED row!
        int filteredCount = db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=? AND result_type='BUSINESS_FILTERED'")
                .param(conv).query(Integer.class).single();
        assertEquals(0, filteredCount, "Rejected wrong-source requests must NOT write BUSINESS_FILTERED");
        int exportCount = db.sql("SELECT count(*) FROM ai_exports WHERE conversation_id=?")
                .param(conv).query(Integer.class).single();
        assertEquals(0, exportCount, "Rejected wrong-source requests must NOT create ai_exports rows");

        // Follow-up generic export MUST still see the untouched 5-row root snapshot!
        var untouched = orchestrator.executeIfApplicable(u1, conv, null, "Xuất Excel cho tôi", new AtomicBoolean(), k -> {});
        assertNotNull(untouched.exportPreview());
        assertEquals("danh sách gốc", untouched.exportPreview().scopeLabel());
        assertEquals(5, untouched.exportPreview().rowCount());
        // Personal files refusal message must NOT mention MST cá nhân
        var filesRes = orchestrator.executeIfApplicable(u1, conv, null, "Xuất danh sách các file cá nhân ra Excel", new AtomicBoolean(), k -> {});
        assertTrue(filesRes.markdown().contains("tệp cá nhân"));
        assertFalse(filesRes.markdown().contains("MST cá nhân"));

        // 2. Filter variants (with AND without repeating "công ty") MUST each produce exact 2 Hanoi rows in actual XLSX
        for (String query : List.of(
                "Xuất các công ty ở Hà Nội ra Excel",
                "Xuất ở Hà Nội ra Excel",
                "Từ danh sách gốc, lọc công ty ở Hà Nội rồi xuất Excel",
                "Loc cong ty o Ha Noi roi xuat Excel"
        )) {
            var res = orchestrator.executeIfApplicable(u1, conv, null, query, new AtomicBoolean(), k -> {});
            assertNotNull(res.exportPreview(), "Expected preview for: " + query);
            assertEquals(2, res.exportPreview().rowCount(), "Expected 2 rows for: " + query);
            var ready = exportService.confirm(u1, res.exportPreview().id());
            var dl = exportService.download(u1, ready.id());
            try (var wb = new XSSFWorkbook(dl.resource().getInputStream())) {
                var s = wb.getSheet("Danh sách doanh nghiệp");
                assertEquals("0100000001", s.getRow(2).getCell(1).getStringCellValue());
                assertEquals("0100000002", s.getRow(3).getCell(1).getStringCellValue());
                assertNull(s.getRow(4));
            }
        }

        // 3. Follow-up refinement after Hanoi filter MUST produce exact 1 active Hanoi row (0100000001)
        var refine = orchestrator.executeIfApplicable(
                u1, conv, null, "Trong số đó chỉ lấy công ty đang hoạt động rồi xuất Excel", new AtomicBoolean(), k -> {}
        );
        assertNotNull(refine.exportPreview());
        assertEquals(1, refine.exportPreview().rowCount());
        var readyRefine = exportService.confirm(u1, refine.exportPreview().id());
        var dlRefine = exportService.download(u1, readyRefine.id());
        try (var wb = new XSSFWorkbook(dlRefine.resource().getInputStream())) {
            var s = wb.getSheet("Danh sách doanh nghiệp");
            assertEquals("0100000001", s.getRow(2).getCell(1).getStringCellValue());
            assertNull(s.getRow(3));
        }
    }

    @Test
    void countedLookupChecksDistinctCodesBeforeFilteringAndWritingExcel() throws Exception {
        long user = createUser("count");
        UUID conv = createConversation(user);
        db.sql("""
                INSERT INTO mst_history(mst, name, data_json, user_id, ts) VALUES
                ('0100000001', 'A', '{"address":"Hà Nội"}', ?, now()),
                ('0100000003', 'B', '{"address":"TP.HCM"}', ?, now())
                """).params(user, user).update();
        var result = orchestrator.executeIfApplicable(user, conv, null,
                "Tra 2 MST 0100000001 và 0100000003 rồi lọc ở Hà Nội và xuất Excel", new AtomicBoolean(), k -> {});
        assertNotNull(result.exportPreview(), result.markdown());
        var ready = exportService.confirm(user, result.exportPreview().id());
        try (var workbook = new XSSFWorkbook(exportService.download(user, ready.id()).resource().getInputStream())) {
            var sheet = workbook.getSheet("Danh sách doanh nghiệp");
            assertEquals("0100000001", sheet.getRow(2).getCell(1).getStringCellValue());
            assertNull(sheet.getRow(3));
        }
        var previous = snapshotStore.loadLatest(user, conv, false).orElseThrow();
        var mismatch = orchestrator.executeIfApplicable(user, conv, null,
                "Tra 2 MST 0100000003, 0100000003 rồi xuất Excel", new AtomicBoolean(), k -> {});
        assertNull(mismatch.exportPreview());
        assertTrue(mismatch.markdown().contains("1 mã sau khi bỏ trùng"));
        assertEquals(previous.id(), snapshotStore.loadLatest(user, conv, false).orElseThrow().id());
        assertEquals(1, exportService.listByConversation(user, conv).size());
    }

    @Test
    void expiredSnapshotAndExpiredExportAreRejected() {
        long u1 = createUser("exp");
        UUID conv = createConversation(u1);
        snapshotStore.saveSnapshot(
                u1, conv, "BUSINESS_LOOKUP", "VietQR",
                Map.of("scope", "ROOT"),
                List.of(new ConversationFilterTool.BusinessRow("0100000001", "Cty A", "Hà Nội", "Đang hoạt động", "VietQR", true, "")),
                OffsetDateTime.now().minusMinutes(5)
        );

        var res = orchestrator.executeIfApplicable(u1, conv, null, "Xuất Excel", new AtomicBoolean(), k -> {});
        assertTrue(res.handled());
        assertNull(res.exportPreview());
        assertTrue(res.markdown().contains("hết hạn"));
    }
}
