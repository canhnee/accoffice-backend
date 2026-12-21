package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;

class ConversationFilterToolTest {

    @Test
    void parsesBusinessFiltersAndMatchesVietnameseAliases() {
        var hn = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội?");
        assertNotNull(hn);
        assertEquals("ha noi", hn.addressKey());
        assertNull(hn.statusKey());

        var hcm = ConversationFilterTool.parseBusinessFilter("Công ty nào ở TP.HCM?");
        assertNotNull(hcm);
        assertEquals("ho chi minh", hcm.addressKey());

        var err = ConversationFilterTool.parseBusinessFilter("Trong danh sách trên mã nào lỗi?");
        assertNotNull(err);
        assertTrue(err.onlyErrors());

        var rowHn = new ConversationFilterTool.BusinessRow("0101234567", "Cty A", "Số 1 Cầu Giấy, TP Hà Nội", "Đang hoạt động", "VietQR", true, "");
        var rowHcm = new ConversationFilterTool.BusinessRow("0301234567", "Cty B", "Quận 1, TP. HCM", "Đang hoạt động", "VietQR", true, "");
        assertTrue(ConversationFilterTool.matchesLocation(rowHn, "ha noi"));
        assertFalse(ConversationFilterTool.matchesLocation(rowHcm, "ha noi"));
        assertTrue(ConversationFilterTool.matchesLocation(rowHcm, "ho chi minh"));
    }

    @Test
    void combinesMultipleBusinessConditionsAndNeverConfusesDnWithDaNang() {
        var combined = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội đang hoạt động?");
        assertNotNull(combined);
        assertEquals("ha noi", combined.addressKey());
        assertEquals("dang hoat dong", combined.statusKey());

        var dnAbbrev = ConversationFilterTool.parseBusinessFilter("Trong số các DN ở Hà Nội?");
        assertNotNull(dnAbbrev);
        assertEquals("ha noi", dnAbbrev.addressKey());
        assertNotEquals("da nang", dnAbbrev.addressKey());
        assertTrue(ConversationFilterTool.isBusinessFollowUpQuestion("DN nào ở Hà Nội?"));

        var unsupported = ConversationFilterTool.parseBusinessFilter("Công ty nào ngành nghề phần mềm?");
        assertNotNull(unsupported);
        assertFalse(unsupported.unsupportedCriteria().isEmpty());
    }

    @Test
    void parsesPersonalFileDateAndTypeCriteriaAndFlagsInvalidOrUnsupported() {
        LocalDate today = LocalDate.of(2026, 12, 21);

        var pdfToday = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi đã tải lên bao nhiêu file PDF?", today);
        assertTrue(pdfToday.filtered());
        assertNull(pdfToday.invalidDateRaw());
        assertEquals(today, pdfToday.fromDate());
        assertEquals(today.plusDays(1), pdfToday.toDateExclusive());
        assertEquals("PDF", pdfToday.fileType());

        var allToday = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi đã tải lên bao nhiêu file?", today);
        assertTrue(allToday.filtered());
        assertNull(allToday.fileType());
        assertEquals("TRUE", ConversationFilterTool.fileTypeSqlCondition(allToday.fileType()));

        var invalidDate = ConversationFilterTool.parsePersonalFileCriteria("Ngày 31/02/2026 tôi đã tải lên bao nhiêu file PDF?", today);
        assertEquals("31/02/2026", invalidDate.invalidDateRaw());
        assertTrue(invalidDate.filtered());

        var unsupportedFolder = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi đã tải lên bao nhiêu file PDF trong thư mục ABC?", today);
        assertFalse(unsupportedFolder.unsupportedCriteria().isEmpty());

        var wordYesterday = ConversationFilterTool.parsePersonalFileCriteria("Hôm qua mình lưu mấy tệp Word?", today);
        assertTrue(wordYesterday.filtered());
        assertEquals(today.minusDays(1), wordYesterday.fromDate());
        assertEquals(today, wordYesterday.toDateExclusive());
        assertEquals("WORD", wordYesterday.fileType());

        var total = ConversationFilterTool.parsePersonalFileCriteria("Tôi đã lưu bao nhiêu file rồi?", today);
        assertFalse(total.filtered());
    }
}
