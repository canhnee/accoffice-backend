package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic local parsers and formatters for Wave 2 (D2.1 business follow-up filter
 * and D2.2 personal file statistics by Vietnam upload date and file type).
 */
public final class ConversationFilterTool {
    public static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_VN = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    public record BusinessRow(
            String mst,
            String name,
            String address,
            String status,
            String source,
            boolean ok,
            String error
    ) {}

    public record BusinessFilter(String kind, String value, String label) {}

    public record PersonalFileCriteria(
            boolean filtered,
            LocalDate fromDate,
            LocalDate toDateExclusive,
            String dateLabel,
            String fileType,
            String fileTypeLabel
    ) {}

    private static final Map<String, List<String>> CITY_ALIASES = Map.of(
            "ha noi", List.of("ha noi", "tp ha noi", "thanh pho ha noi", "hn"),
            "ho chi minh", List.of("ho chi minh", "tp ho chi minh", "tp hcm", "tphcm", "hcm", "sai gon"),
            "da nang", List.of("da nang", "tp da nang", "dn"),
            "hai phong", List.of("hai phong", "tp hai phong", "hp"),
            "can tho", List.of("can tho", "tp can tho")
    );

    private static final Pattern LOCATION_AFTER = Pattern.compile(
            "\\b(?:o|tai|dia chi|thuoc|tinh|thanh pho)\\s+([\\p{L}0-9\\s]{2,40}?)(?:\\s+(?:khong|ko|nhi|nhe|vay|the|nao|la|duoc|chua)|[?.,!]|$)"
    );
    private static final Pattern EXPLICIT_DATE = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}))?\\b");

    private ConversationFilterTool() {}

    public static BusinessFilter parseBusinessFilter(String question) {
        String q = AiKnowledgeService.fold(question);
        if (q.matches(".*\\b(loi|that bai|khong tra duoc|khong tim thay|bi loi)\\b.*")) {
            return new BusinessFilter("ERROR", "error", "mã tra cứu lỗi");
        }
        if (q.matches(".*\\b(ngung hoat dong|tam ngung|da dong|nghi|giai the)\\b.*")) {
            return new BusinessFilter("STATUS", "ngung", "trạng thái ngừng/tạm ngừng");
        }
        if (q.matches(".*\\b(dang hoat dong|con hoat dong|hoat dong binh thuong)\\b.*")) {
            return new BusinessFilter("STATUS", "dang hoat dong", "trạng thái đang hoạt động");
        }

        // Check known city/province aliases first for accurate Vietnamese matching.
        for (var entry : CITY_ALIASES.entrySet()) {
            for (String alias : entry.getValue()) {
                if (Pattern.compile("\\b" + Pattern.quote(alias) + "\\b").matcher(q).find()) {
                    String display = switch (entry.getKey()) {
                        case "ha noi" -> "Hà Nội";
                        case "ho chi minh" -> "TP. Hồ Chí Minh";
                        case "da nang" -> "Đà Nẵng";
                        case "hai phong" -> "Hải Phòng";
                        case "can tho" -> "Cần Thơ";
                        default -> entry.getKey();
                    };
                    return new BusinessFilter("ADDRESS", entry.getKey(), "địa chỉ tại " + display);
                }
            }
        }

        Matcher m = LOCATION_AFTER.matcher(q);
        if (m.find()) {
            String raw = m.group(1).strip();
            if (!raw.isBlank() && !raw.equals("dau") && !raw.equals("day") && !raw.equals("tren")) {
                return new BusinessFilter("ADDRESS", raw, "địa chỉ chứa \"" + raw + "\"");
            }
        }
        return null;
    }

    public static boolean matchesLocation(BusinessRow row, String addressKey) {
        String addr = " " + AiKnowledgeService.fold(row.address()) + " ";
        List<String> aliases = CITY_ALIASES.getOrDefault(addressKey, List.of(addressKey));
        for (String alias : aliases) {
            if (addr.contains(" " + alias + " ") || addr.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    public static PersonalFileCriteria parsePersonalFileCriteria(String question, LocalDate todayVn) {
        String q = AiKnowledgeService.fold(question);

        LocalDate from = null;
        LocalDate to = null;
        String dateLabel = null;

        Matcher dm = EXPLICIT_DATE.matcher(question);
        if (dm.find()) {
            int day = Integer.parseInt(dm.group(1));
            int month = Integer.parseInt(dm.group(2));
            int year = dm.group(3) != null ? Integer.parseInt(dm.group(3)) : todayVn.getYear();
            try {
                LocalDate parsed = LocalDate.of(year, month, day);
                from = parsed;
                to = parsed.plusDays(1);
                dateLabel = "ngày " + parsed.format(DATE_VN);
            } catch (Exception ignored) {
                // Keep null to signal invalid/missing date below
            }
        } else if (q.contains("hom qua")) {
            from = todayVn.minusDays(1);
            to = todayVn;
            dateLabel = "hôm qua (" + from.format(DATE_VN) + ")";
        } else if (q.contains("hom nay")) {
            from = todayVn;
            to = todayVn.plusDays(1);
            dateLabel = "hôm nay (" + from.format(DATE_VN) + ")";
        } else if (q.contains("7 ngay")) {
            from = todayVn.minusDays(6);
            to = todayVn.plusDays(1);
            dateLabel = "7 ngày gần nhất (" + from.format(DATE_VN) + " – " + todayVn.format(DATE_VN) + ")";
        } else if (q.contains("tuan nay")) {
            from = todayVn.minusDays(todayVn.getDayOfWeek().getValue() - 1L);
            to = todayVn.plusDays(1);
            dateLabel = "tuần này (" + from.format(DATE_VN) + " – " + todayVn.format(DATE_VN) + ")";
        } else if (q.contains("thang nay")) {
            from = todayVn.withDayOfMonth(1);
            to = todayVn.plusDays(1);
            dateLabel = "tháng này (" + from.format(DATE_VN) + " – " + todayVn.format(DATE_VN) + ")";
        }

        String fileType = null;
        String fileTypeLabel = null;
        if (Pattern.compile("\\bpdf\\b").matcher(q).find()) {
            fileType = "PDF";
            fileTypeLabel = "PDF";
        } else if (Pattern.compile("\\b(word|docx|doc)\\b").matcher(q).find()) {
            fileType = "WORD";
            fileTypeLabel = "Word";
        } else if (Pattern.compile("\\b(excel|xlsx|xls|csv)\\b").matcher(q).find()) {
            fileType = "EXCEL";
            fileTypeLabel = "Excel";
        } else if (Pattern.compile("\\b(anh|hinh anh|image|png|jpg|jpeg|webp|gif)\\b").matcher(q).find()) {
            fileType = "IMAGE";
            fileTypeLabel = "ảnh";
        } else if (Pattern.compile("\\b(zip|rar|7z|nen)\\b").matcher(q).find()) {
            fileType = "ARCHIVE";
            fileTypeLabel = "tệp nén";
        }

        boolean filtered = from != null || fileType != null;
        return new PersonalFileCriteria(filtered, from, to, dateLabel, fileType, fileTypeLabel);
    }

    public static String fileTypeSqlCondition(String fileType) {
        if (fileType == null) return "TRUE";
        return switch (fileType) {
            case "PDF" -> "(LOWER(mime) = 'application/pdf' OR LOWER(name) LIKE '%.pdf')";
            case "WORD" -> "(LOWER(mime) LIKE '%word%' OR LOWER(name) LIKE '%.doc' OR LOWER(name) LIKE '%.docx')";
            case "EXCEL" -> "(LOWER(mime) LIKE '%spreadsheet%' OR LOWER(mime) LIKE '%excel%' OR LOWER(mime) = 'text/csv' OR LOWER(name) LIKE '%.xls' OR LOWER(name) LIKE '%.xlsx' OR LOWER(name) LIKE '%.csv')";
            case "IMAGE" -> "(LOWER(mime) LIKE 'image/%' OR LOWER(name) ~ '\\.(png|jpe?g|webp|gif)$')";
            case "ARCHIVE" -> "(LOWER(mime) LIKE '%zip%' OR LOWER(mime) LIKE '%rar%' OR LOWER(name) ~ '\\.(zip|rar|7z)$')";
            default -> "TRUE";
        };
    }

    public static boolean isBusinessFollowUpQuestion(String question) {
        String q = AiKnowledgeService.fold(question);
        boolean refersSet = Pattern.compile("\\b(trong so do|trong danh sach|danh sach tren|so tren|cac cong ty do|nhung cong ty do|cac dn do|vua tra|moi tra|cong ty nao|doanh nghiep nao|ma nao)\\b")
                .matcher(q).find();
        boolean hasFilter = Pattern.compile("\\b(ha noi|hn|ho chi minh|hcm|tphcm|sai gon|da nang|hai phong|can tho|dia chi|tinh|thanh pho|hoat dong|ngung|tam ngung|loi|that bai|loc)\\b")
                .matcher(q).find()
                || LOCATION_AFTER.matcher(q).find();
        return refersSet && hasFilter;
    }
}
