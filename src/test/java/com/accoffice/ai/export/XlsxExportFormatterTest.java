package com.accoffice.ai.export;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class XlsxExportFormatterTest {

    @Test
    void rendersReadableVietnameseXlsxWithLeadingZerosAndFormulaProtection() throws Exception {
        var formatter = new XlsxExportFormatter();
        var data = new ExportFormatter.ExportData(
                "Danh sách tra cứu MST doanh nghiệp (danh sách đã lọc)",
                "danh sách đã lọc",
                "địa chỉ tại Hà Nội",
                "VietQR / bộ nhớ đệm 24 giờ",
                "10:30 21/12/2026 (giờ Việt Nam)",
                "10:31 21/12/2026 (giờ Việt Nam)",
                AiExportService.BUSINESS_COLUMNS,
                List.of(
                        List.of("1", "0012345678", "=SUM(A1:A2)", "Quận Ba Đình, Hà Nội", "Đang hoạt động", "VietQR", "Thành công", ""),
                        List.of("2", "0109732442", "+cmd|' /C calc'!A0", "Cầu Giấy, Hà Nội", "@Đang hoạt động", "VietQR (bộ nhớ đệm)", "Thành công", "-lỗi giả")
                ),
                1
        );

        byte[] bytes = formatter.render(data);
        assertTrue(bytes.length > 0);

        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            var sheet = wb.getSheet("Danh sách doanh nghiệp");
            assertNotNull(sheet);
            assertEquals("Mã số thuế", sheet.getRow(1).getCell(1).getStringCellValue());

            // Verify leading zeros preserved as STRING
            var mstCell = sheet.getRow(2).getCell(1);
            assertEquals(CellType.STRING, mstCell.getCellType());
            assertEquals("0012345678", mstCell.getStringCellValue());

            // Verify formula injection sanitized
            assertEquals("'=SUM(A1:A2)", sheet.getRow(2).getCell(2).getStringCellValue());
            assertEquals("'+cmd|' /C calc'!A0", sheet.getRow(3).getCell(2).getStringCellValue());
            assertEquals("'@Đang hoạt động", sheet.getRow(3).getCell(4).getStringCellValue());
            assertEquals("'-lỗi giả", sheet.getRow(3).getCell(7).getStringCellValue());

            // Verify metadata sheet
            var meta = wb.getSheet("Thông tin xuất");
            assertNotNull(meta);
            assertEquals("danh sách đã lọc", meta.getRow(1).getCell(1).getStringCellValue());
            assertEquals("địa chỉ tại Hà Nội", meta.getRow(2).getCell(1).getStringCellValue());
            assertEquals("2", meta.getRow(6).getCell(1).getStringCellValue());
            assertEquals("1", meta.getRow(7).getCell(1).getStringCellValue());
        }
    }
}
