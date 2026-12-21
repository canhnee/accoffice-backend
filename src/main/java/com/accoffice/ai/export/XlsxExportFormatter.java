package com.accoffice.ai.export;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * Produces real .xlsx files with:
 * - Leading zeros preserved (MST and identifiers always written as text format '@')
 * - Full UTF-8 Vietnamese headers and readable auto-sized columns
 * - Metadata sheet with source, lookup timestamp, scope, and filter criteria
 * - Excel Formula Injection protection (prefixes leading =, +, -, @, \t, \r with ')
 */
@Component
public class XlsxExportFormatter implements ExportFormatter {
    public static final String FORMAT = "XLSX";
    public static final String CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @Override
    public String format() {
        return FORMAT;
    }

    @Override
    public String contentType() {
        return CONTENT_TYPE;
    }

    @Override
    public String extension() {
        return ".xlsx";
    }

    /** Prevent Excel/Calc formula injection for untrusted external API strings. */
    public static String sanitizeFormula(String value) {
        if (value == null || value.isEmpty()) return "";
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + value;
        }
        String stripped = value.stripLeading();
        if (!stripped.isEmpty()) {
            char sf = stripped.charAt(0);
            if (sf == '=' || sf == '+' || sf == '-' || sf == '@') {
                return "'" + value;
            }
        }
        return value;
    }

    @Override
    public byte[] render(ExportData data) throws IOException {
        try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            DataFormat dataFormat = workbook.createDataFormat();
            short textFormat = dataFormat.getFormat("@");

            CellStyle titleStyle = workbook.createCellStyle();
            Font titleFont = workbook.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setColor(IndexedColors.WHITE.getIndex());
            titleStyle.setFont(titleFont);
            titleStyle.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            titleStyle.setAlignment(HorizontalAlignment.LEFT);

            CellStyle headerStyle = workbook.createCellStyle();
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.DARK_BLUE.getIndex());
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.LEFT);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(headerStyle);
            headerStyle.setWrapText(true);

            CellStyle textStyle = workbook.createCellStyle();
            textStyle.setDataFormat(textFormat);
            textStyle.setVerticalAlignment(VerticalAlignment.TOP);
            textStyle.setWrapText(true);
            applyThinBorders(textStyle);

            CellStyle metaLabelStyle = workbook.createCellStyle();
            Font metaLabelFont = workbook.createFont();
            metaLabelFont.setBold(true);
            metaLabelStyle.setFont(metaLabelFont);
            metaLabelStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            metaLabelStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            applyThinBorders(metaLabelStyle);

            CellStyle metaValueStyle = workbook.createCellStyle();
            metaValueStyle.setDataFormat(textFormat);
            metaValueStyle.setWrapText(true);
            applyThinBorders(metaValueStyle);

            // Sheet 1: Data
            Sheet dataSheet = workbook.createSheet("Danh sách doanh nghiệp");
            int colCount = Math.max(1, data.columns().size());

            Row titleRow = dataSheet.createRow(0);
            titleRow.setHeightInPoints(26);
            Cell titleCell = titleRow.createCell(0);
            titleCell.setCellValue(sanitizeFormula(data.title()));
            titleCell.setCellStyle(titleStyle);
            if (colCount > 1) {
                dataSheet.addMergedRegion(new CellRangeAddress(0, 0, 0, colCount - 1));
            }

            Row headerRow = dataSheet.createRow(1);
            headerRow.setHeightInPoints(22);
            for (int c = 0; c < data.columns().size(); c++) {
                Cell cell = headerRow.createCell(c, CellType.STRING);
                cell.setCellValue(sanitizeFormula(data.columns().get(c)));
                cell.setCellStyle(headerStyle);
            }

            List<List<String>> rows = data.rows();
            for (int r = 0; r < rows.size(); r++) {
                Row row = dataSheet.createRow(r + 2);
                List<String> values = rows.get(r);
                for (int c = 0; c < colCount; c++) {
                    Cell cell = row.createCell(c, CellType.STRING);
                    String raw = c < values.size() && values.get(c) != null ? values.get(c) : "";
                    cell.setCellValue(sanitizeFormula(raw));
                    cell.setCellStyle(textStyle);
                }
            }

            dataSheet.createFreezePane(0, 2);
            for (int c = 0; c < colCount; c++) {
                int maxLen = data.columns().get(c).length();
                for (List<String> row : rows) {
                    if (c < row.size() && row.get(c) != null) {
                        maxLen = Math.max(maxLen, Math.min(row.get(c).length(), 60));
                    }
                }
                int widthChars = Math.min(55, Math.max(10, maxLen + 4));
                dataSheet.setColumnWidth(c, widthChars * 256);
            }

            // Sheet 2: Metadata / provenance
            Sheet metaSheet = workbook.createSheet("Thông tin xuất");
            String[][] meta = {
                    {"Tiêu đề", data.title()},
                    {"Phạm vi dữ liệu", data.scopeLabel()},
                    {"Điều kiện lọc", data.filterCriteria().isBlank() ? "Không có (toàn bộ tập dữ liệu)" : data.filterCriteria()},
                    {"Nguồn dữ liệu", data.sourceLabel()},
                    {"Thời điểm tra cứu", data.lookupTimeLabel()},
                    {"Thời điểm tạo file", data.exportedAtLabel()},
                    {"Tổng số dòng xuất", String.valueOf(rows.size())},
                    {"Số bản ghi lỗi tra cứu", String.valueOf(data.errorRowCount())},
                    {"Lưu ý bảo mật", "File tạm được tạo theo xác nhận người dùng từ AccOffice. Không tự động lưu vào kho cá nhân/kho chung."}
            };
            for (int i = 0; i < meta.length; i++) {
                Row row = metaSheet.createRow(i);
                Cell labelCell = row.createCell(0, CellType.STRING);
                labelCell.setCellValue(meta[i][0]);
                labelCell.setCellStyle(metaLabelStyle);
                Cell valCell = row.createCell(1, CellType.STRING);
                valCell.setCellValue(sanitizeFormula(meta[i][1]));
                valCell.setCellStyle(metaValueStyle);
            }
            metaSheet.setColumnWidth(0, 26 * 256);
            metaSheet.setColumnWidth(1, 70 * 256);

            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static void applyThinBorders(CellStyle style) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setTopBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
        style.setBottomBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
        style.setLeftBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
        style.setRightBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
    }
}
