package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ConversationFilterToolTest {

    @Test
    void parsesSingleAndOrLocationsAndErrors() {
        var hn = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội?");
        assertNotNull(hn);
        assertEquals(List.of("ha noi"), hn.addressKeys());
        assertNull(hn.statusKey());

        var orCities = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội hoặc Đà Nẵng?");
        assertNotNull(orCities);
        assertEquals(List.of("ha noi", "da nang"), orCities.addressKeys());

        var errWithCity = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội bị lỗi tra cứu?");
        assertNotNull(errWithCity);
        assertTrue(errWithCity.onlyErrors());
        assertEquals(List.of("ha noi"), errWithCity.addressKeys());

        var rootAsk = ConversationFilterTool.parseBusinessFilter("Trong danh sách gốc công ty nào ở TP.HCM?");
        assertNotNull(rootAsk);
        assertTrue(rootAsk.useRootSet());
        assertEquals(List.of("ho chi minh"), rootAsk.addressKeys());

        var notHn = ConversationFilterTool.parseBusinessFilter("Công ty nào không ở Hà Nội?");
        assertNotNull(notHn);
        assertTrue(notHn.negateLocation());
        assertEquals(List.of("ha noi"), notHn.addressKeys());

        var notActive = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào không đang hoạt động?");
        assertNotNull(notActive);
        assertTrue(notActive.negateStatus());
        assertEquals("dang hoat dong", notActive.statusKey());
    }

    @Test
    void combinesMultipleBusinessConditionsAndNeverConfusesDnWithDaNang() {
        var combined = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội đang hoạt động?");
        assertNotNull(combined);
        assertEquals(List.of("ha noi"), combined.addressKeys());
        assertEquals("dang hoat dong", combined.statusKey());

        var dnAbbrev = ConversationFilterTool.parseBusinessFilter("Trong số các DN ở Hà Nội?");
        assertNotNull(dnAbbrev);
        assertEquals(List.of("ha noi"), dnAbbrev.addressKeys());
        assertFalse(dnAbbrev.addressKeys().contains("da nang"));
        assertTrue(ConversationFilterTool.isBusinessFollowUpQuestion("DN nào ở Hà Nội?"));

        var rowHn = new ConversationFilterTool.BusinessRow("0101", "A", "Ba Đình, Hà Nội", "Đang hoạt động", "VietQR", true, "");
        var rowDn = new ConversationFilterTool.BusinessRow("0401", "D", "Hải Châu, Đà Nẵng", "", "VietQR", true, "");
        assertTrue(ConversationFilterTool.matchesAnyLocation(rowHn, List.of("ha noi", "da nang")));
        assertTrue(ConversationFilterTool.matchesAnyLocation(rowDn, List.of("ha noi", "da nang")));
        assertFalse(ConversationFilterTool.matchesAnyLocation(rowHn, List.of("ho chi minh")));
    }

    @Test
    void parsesMultiFileTypesMp4DateRangesInvalidDatesAndUnknownExtensions() {
        LocalDate today = LocalDate.of(2026, 12, 21);

        var mp4 = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi tải bao nhiêu file MP4?", today);
        assertEquals(List.of("MP4"), mp4.fileTypes());
        assertFalse(mp4.negateFileTypes());
        String mp4Sql = ConversationFilterTool.fileTypesSqlCondition(mp4.fileTypes(), mp4.negateFileTypes());
        assertTrue(mp4Sql.contains("mp4") && !mp4Sql.contains("mov"));

        var jpg = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file JPG?", today);
        assertEquals(List.of("JPG"), jpg.fileTypes());
        String jpgSql = ConversationFilterTool.fileTypesSqlCondition(jpg.fileTypes(), jpg.negateFileTypes());
        assertTrue(jpgSql.contains("jpeg") && !jpgSql.contains("png"));

        var imgGroup = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file ảnh?", today);
        assertEquals(List.of("IMAGE"), imgGroup.fileTypes());
        assertTrue(ConversationFilterTool.fileTypesSqlCondition(imgGroup.fileTypes(), false).contains("png"));

        var notPdf = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file không phải PDF?", today);
        assertEquals(List.of("PDF"), notPdf.fileTypes());
        assertTrue(notPdf.negateFileTypes());
        assertTrue(ConversationFilterTool.fileTypesSqlCondition(notPdf.fileTypes(), true).startsWith("(NOT "));

        var pdfAndWord = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file PDF và Word?", today);
        assertEquals(List.of("PDF", "WORD"), pdfAndWord.fileTypes());
        String sql = ConversationFilterTool.fileTypesSqlCondition(pdfAndWord.fileTypes());
        assertTrue(sql.contains("application/pdf") && sql.contains("word") && sql.contains(" OR "));

        var range = ConversationFilterTool.parsePersonalFileCriteria("Từ 01/12 đến 21/12 tôi tải bao nhiêu file?", today);
        assertNull(range.invalidDateRaw());
        assertEquals(LocalDate.of(2026, 12, 1), range.fromDate());
        assertEquals(LocalDate.of(2026, 12, 22), range.toDateExclusive());

        var reversedRange = ConversationFilterTool.parsePersonalFileCriteria("Từ 21/12/2026 đến 01/12/2026 tôi tải bao nhiêu file?", today);
        assertNotNull(reversedRange.invalidDateRaw());

        var invalidDate = ConversationFilterTool.parsePersonalFileCriteria("Ngày 31/02/2026 tôi đã tải lên bao nhiêu file PDF?", today);
        assertEquals("31/02/2026", invalidDate.invalidDateRaw());

        var unknownExt = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi tải bao nhiêu file psd?", today);
        assertTrue(unknownExt.unsupportedCriteria().contains("định dạng .psd"));

        var unsupportedFolder = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi đã tải lên bao nhiêu file PDF trong thư mục ABC?", today);
        assertTrue(unsupportedFolder.unsupportedCriteria().contains("thu muc"));
    }
}
