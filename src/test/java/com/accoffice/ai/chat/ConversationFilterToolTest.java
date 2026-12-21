package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;

class ConversationFilterToolTest {

    @Test
    void parsesBusinessFiltersAndMatchesVietnameseAliases() {
        var hn = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội?");
        assertNotNull(hn);
        assertEquals("ADDRESS", hn.kind());
        assertEquals("ha noi", hn.value());

        var hcm = ConversationFilterTool.parseBusinessFilter("Công ty nào ở TP.HCM?");
        assertNotNull(hcm);
        assertEquals("ho chi minh", hcm.value());

        var err = ConversationFilterTool.parseBusinessFilter("Trong danh sách trên mã nào lỗi?");
        assertNotNull(err);
        assertEquals("ERROR", err.kind());

        var rowHn = new ConversationFilterTool.BusinessRow("0101234567", "Cty A", "Số 1 Cầu Giấy, TP Hà Nội", "Đang hoạt động", "VietQR", true, "");
        var rowHcm = new ConversationFilterTool.BusinessRow("0301234567", "Cty B", "Quận 1, TP. HCM", "Đang hoạt động", "VietQR", true, "");
        assertTrue(ConversationFilterTool.matchesLocation(rowHn, "ha noi"));
        assertFalse(ConversationFilterTool.matchesLocation(rowHcm, "ha noi"));
        assertTrue(ConversationFilterTool.matchesLocation(rowHcm, "ho chi minh"));
    }

    @Test
    void parsesPersonalFileDateAndTypeCriteria() {
        LocalDate today = LocalDate.of(2026, 12, 21);

        var pdfToday = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi đã tải lên bao nhiêu file PDF?", today);
        assertTrue(pdfToday.filtered());
        assertEquals(today, pdfToday.fromDate());
        assertEquals(today.plusDays(1), pdfToday.toDateExclusive());
        assertEquals("PDF", pdfToday.fileType());

        var wordYesterday = ConversationFilterTool.parsePersonalFileCriteria("Hôm qua mình lưu mấy tệp Word?", today);
        assertTrue(wordYesterday.filtered());
        assertEquals(today.minusDays(1), wordYesterday.fromDate());
        assertEquals(today, wordYesterday.toDateExclusive());
        assertEquals("WORD", wordYesterday.fileType());

        var total = ConversationFilterTool.parsePersonalFileCriteria("Tôi đã lưu bao nhiêu file rồi?", today);
        assertFalse(total.filtered());
    }
}
