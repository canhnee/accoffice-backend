package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ConversationFilterToolTest {

    @Test
    void parsesSingleOrAndIncludeExcludeLocationsAndErrors() {
        var hn = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội?");
        assertNotNull(hn);
        assertEquals(List.of("ha noi"), hn.includeAddressKeys());
        assertTrue(hn.excludeAddressKeys().isEmpty());
        assertNull(hn.includeStatusKey());

        var orCities = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội hoặc Đà Nẵng?");
        assertNotNull(orCities);
        assertEquals(List.of("ha noi", "da nang"), orCities.includeAddressKeys());
        assertTrue(orCities.excludeAddressKeys().isEmpty());

        var errWithCity = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội bị lỗi tra cứu?");
        assertNotNull(errWithCity);
        assertTrue(errWithCity.onlyErrors());
        assertEquals(List.of("ha noi"), errWithCity.includeAddressKeys());

        var rootAsk = ConversationFilterTool.parseBusinessFilter("Trong danh sách gốc công ty nào ở TP.HCM?");
        assertNotNull(rootAsk);
        assertTrue(rootAsk.useRootSet());
        assertEquals(List.of("ho chi minh"), rootAsk.includeAddressKeys());

        var notHn = ConversationFilterTool.parseBusinessFilter("Công ty nào không ở Hà Nội?");
        assertNotNull(notHn);
        assertTrue(notHn.includeAddressKeys().isEmpty());
        assertEquals(List.of("ha noi"), notHn.excludeAddressKeys());

        var hnNotHcm = ConversationFilterTool.parseBusinessFilter("Trong danh sách gốc công ty nào ở Hà Nội nhưng không ở TP.HCM?");
        assertNotNull(hnNotHcm);
        assertTrue(hnNotHcm.useRootSet());
        assertEquals(List.of("ha noi"), hnNotHcm.includeAddressKeys());
        assertEquals(List.of("ho chi minh"), hnNotHcm.excludeAddressKeys());
        assertTrue(hnNotHcm.unsupportedCriteria().isEmpty());

        var hnOrBn = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội hoặc Bắc Ninh?");
        assertNotNull(hnOrBn);
        assertEquals(List.of("ha noi", "bac ninh"), hnOrBn.includeAddressKeys());

        var bnOrHn = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Bắc Ninh hoặc Hà Nội?");
        assertNotNull(bnOrHn);
        assertEquals(List.of("bac ninh", "ha noi"), bnOrHn.includeAddressKeys());

        var threePlaces = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Bắc Ninh, Bình Dương hoặc Hà Nội?");
        assertNotNull(threePlaces);
        assertEquals(List.of("bac ninh", "binh duong", "ha noi"), threePlaces.includeAddressKeys());

        var notHnOrBn = ConversationFilterTool.parseBusinessFilter("Công ty nào không ở Hà Nội hoặc Bắc Ninh?");
        assertNotNull(notHnOrBn);
        assertTrue(notHnOrBn.includeAddressKeys().isEmpty());
        assertEquals(List.of("ha noi", "bac ninh"), notHnOrBn.excludeAddressKeys());

        var hnOrBnNotHcm = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội hoặc Bắc Ninh nhưng không ở TP.HCM?");
        assertNotNull(hnOrBnNotHcm);
        assertEquals(List.of("ha noi", "bac ninh"), hnOrBnNotHcm.includeAddressKeys());
        assertEquals(List.of("ho chi minh"), hnOrBnNotHcm.excludeAddressKeys());

        var orNotOne = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội hoặc Đà Nẵng nhưng không ở TP.HCM?");
        assertNotNull(orNotOne);
        assertEquals(List.of("ha noi", "da nang"), orNotOne.includeAddressKeys());
        assertEquals(List.of("ho chi minh"), orNotOne.excludeAddressKeys());

        var notTwoOr = ConversationFilterTool.parseBusinessFilter("Công ty nào không ở Hà Nội hoặc Đà Nẵng?");
        assertNotNull(notTwoOr);
        assertTrue(notTwoOr.includeAddressKeys().isEmpty());
        assertEquals(List.of("ha noi", "da nang"), notTwoOr.excludeAddressKeys());

        var notHnActive = ConversationFilterTool.parseBusinessFilter("Công ty nào không ở Hà Nội và đang hoạt động?");
        assertNotNull(notHnActive);
        assertEquals(List.of("ha noi"), notHnActive.excludeAddressKeys());
        assertEquals("dang hoat dong", notHnActive.includeStatusKey());

        var hnNotActive = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội và không đang hoạt động?");
        assertNotNull(hnNotActive);
        assertEquals(List.of("ha noi"), hnNotActive.includeAddressKeys());
        assertEquals("dang hoat dong", hnNotActive.excludeStatusKey());

        var notActive = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào không đang hoạt động?");
        assertNotNull(notActive);
        assertEquals("dang hoat dong", notActive.excludeStatusKey());
        assertNull(notActive.includeStatusKey());

        var contradiction = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội nhưng không ở Hà Nội?");
        assertNotNull(contradiction);
        assertFalse(contradiction.unsupportedCriteria().isEmpty());

        var unclearExclude = ConversationFilterTool.parseBusinessFilter("Công ty nào ở Hà Nội ngoại trừ?");
        assertNotNull(unclearExclude);
        assertFalse(unclearExclude.unsupportedCriteria().isEmpty());
    }

    @Test
    void combinesMultipleBusinessConditionsAndNeverConfusesDnWithDaNang() {
        var combined = ConversationFilterTool.parseBusinessFilter("Trong số đó công ty nào ở Hà Nội đang hoạt động?");
        assertNotNull(combined);
        assertEquals(List.of("ha noi"), combined.includeAddressKeys());
        assertEquals("dang hoat dong", combined.includeStatusKey());

        var dnAbbrev = ConversationFilterTool.parseBusinessFilter("Trong số các DN ở Hà Nội?");
        assertNotNull(dnAbbrev);
        assertEquals(List.of("ha noi"), dnAbbrev.includeAddressKeys());
        assertFalse(dnAbbrev.includeAddressKeys().contains("da nang"));
        assertTrue(ConversationFilterTool.isBusinessFollowUpQuestion("DN nào ở Hà Nội?"));

        var rowHn = new ConversationFilterTool.BusinessRow("0101", "A", "Ba Đình, Hà Nội", "Đang hoạt động", "VietQR", true, "");
        var rowDn = new ConversationFilterTool.BusinessRow("0401", "D", "Hải Châu, Đà Nẵng", "", "VietQR", true, "");
        assertTrue(ConversationFilterTool.matchesAnyLocation(rowHn, List.of("ha noi", "da nang")));
        assertTrue(ConversationFilterTool.matchesAnyLocation(rowDn, List.of("ha noi", "da nang")));
        assertFalse(ConversationFilterTool.matchesAnyLocation(rowHn, List.of("ho chi minh")));
    }

    @Test
    void parsesIncludeExcludeFileTypesExactExtensionsDateRangesAndUnsupported() {
        LocalDate today = LocalDate.of(2026, 12, 21);

        var mp4 = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi tải bao nhiêu file MP4?", today);
        assertEquals(List.of("MP4"), mp4.includeFileTypes());
        assertTrue(mp4.excludeFileTypes().isEmpty());
        String mp4Sql = ConversationFilterTool.fileTypesSqlCondition(mp4.includeFileTypes(), mp4.excludeFileTypes());
        assertTrue(mp4Sql.contains("mp4") && !mp4Sql.contains("mov"));

        var jpg = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file JPG?", today);
        assertEquals(List.of("JPG"), jpg.includeFileTypes());
        String jpgSql = ConversationFilterTool.fileTypesSqlCondition(jpg.includeFileTypes(), jpg.excludeFileTypes());
        assertTrue(jpgSql.contains("jpeg") && !jpgSql.contains("png"));

        var imgGroup = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file ảnh?", today);
        assertEquals(List.of("IMAGE"), imgGroup.includeFileTypes());
        assertTrue(ConversationFilterTool.fileTypesSqlCondition(imgGroup.includeFileTypes(), imgGroup.excludeFileTypes()).contains("png"));

        // INCLUDE + EXCLUDE combinations (must NOT negate the whole list)
        var imgNotPng = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi có bao nhiêu file ảnh không phải PNG?", today);
        assertEquals(List.of("IMAGE"), imgNotPng.includeFileTypes());
        assertEquals(List.of("PNG"), imgNotPng.excludeFileTypes());
        assertTrue(imgNotPng.unsupportedCriteria().isEmpty());
        String imgNotPngSql = ConversationFilterTool.fileTypesSqlCondition(imgNotPng.includeFileTypes(), imgNotPng.excludeFileTypes());
        assertTrue(imgNotPngSql.contains("image/%") && imgNotPngSql.contains("AND (NOT "));

        var videoNotMp4 = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi có bao nhiêu file video không phải MP4?", today);
        assertEquals(List.of("VIDEO"), videoNotMp4.includeFileTypes());
        assertEquals(List.of("MP4"), videoNotMp4.excludeFileTypes());
        assertTrue(videoNotMp4.unsupportedCriteria().isEmpty());

        var exceptPdf = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi có bao nhiêu file trừ PDF?", today);
        assertTrue(exceptPdf.includeFileTypes().isEmpty());
        assertEquals(List.of("PDF"), exceptPdf.excludeFileTypes());
        assertTrue(exceptPdf.unsupportedCriteria().isEmpty());
        assertFalse(exceptPdf.unsupportedCriteria().contains("định dạng .tru"));

        // Diacritic collision regression: "lưu trữ" (trữ) must NOT be treated as exclusion "trừ"
        var archivedPdf = ConversationFilterTool.parsePersonalFileCriteria("Tôi đã lưu trữ bao nhiêu file PDF?", today);
        assertEquals(List.of("PDF"), archivedPdf.includeFileTypes());
        assertTrue(archivedPdf.excludeFileTypes().isEmpty());
        assertTrue(archivedPdf.unsupportedCriteria().isEmpty());

        var archivedExceptPdf = ConversationFilterTool.parsePersonalFileCriteria("Tôi đã lưu trữ bao nhiêu file trừ PDF?", today);
        assertTrue(archivedExceptPdf.includeFileTypes().isEmpty());
        assertEquals(List.of("PDF"), archivedExceptPdf.excludeFileTypes());
        assertTrue(archivedExceptPdf.unsupportedCriteria().isEmpty());

        var unaccentedArchivedPdf = ConversationFilterTool.parsePersonalFileCriteria("Toi da luu tru bao nhieu file PDF?", today);
        assertEquals(List.of("PDF"), unaccentedArchivedPdf.includeFileTypes());
        assertTrue(unaccentedArchivedPdf.excludeFileTypes().isEmpty());

        var notPdf = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file không phải PDF?", today);
        assertTrue(notPdf.includeFileTypes().isEmpty());
        assertEquals(List.of("PDF"), notPdf.excludeFileTypes());
        assertTrue(ConversationFilterTool.fileTypesSqlCondition(notPdf.includeFileTypes(), notPdf.excludeFileTypes()).startsWith("(NOT "));

        var imgExceptPngGif = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file ảnh trừ PNG và GIF?", today);
        assertEquals(List.of("IMAGE"), imgExceptPngGif.includeFileTypes());
        assertEquals(List.of("PNG", "GIF"), imgExceptPngGif.excludeFileTypes());

        var notPdfOnlyImg = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file không phải PDF chỉ tính ảnh?", today);
        assertEquals(List.of("IMAGE"), notPdfOnlyImg.includeFileTypes());
        assertEquals(List.of("PDF"), notPdfOnlyImg.excludeFileTypes());

        var contradiction = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file PDF nhưng không phải PDF?", today);
        assertFalse(contradiction.unsupportedCriteria().isEmpty());

        var unclearNeg = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi có bao nhiêu file trừ?", today);
        assertFalse(unclearNeg.unsupportedCriteria().isEmpty());

        var unknownExc = ConversationFilterTool.parsePersonalFileCriteria("Hôm nay tôi có bao nhiêu file trừ PSD?", today);
        assertTrue(unknownExc.unsupportedCriteria().contains("định dạng .psd"));

        var pdfAndWord = ConversationFilterTool.parsePersonalFileCriteria("Bao nhiêu file PDF và Word?", today);
        assertEquals(List.of("PDF", "WORD"), pdfAndWord.includeFileTypes());
        String sql = ConversationFilterTool.fileTypesSqlCondition(pdfAndWord.includeFileTypes(), pdfAndWord.excludeFileTypes());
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
