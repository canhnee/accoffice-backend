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

    public record BusinessFilter(
            boolean onlyErrors,
            String addressKey,
            String addressLabel,
            String statusKey,
            String statusLabel,
            List<String> unsupportedCriteria
    ) {
        public boolean hasAnySupportedCondition() {
            return onlyErrors || addressKey != null || statusKey != null;
        }

        public String describe() {
            List<String> parts = new ArrayList<>();
            if (onlyErrors) parts.add("mã tra cứu lỗi");
            if (addressLabel != null) parts.add(addressLabel);
            if (statusLabel != null) parts.add(statusLabel);
            return String.join(" và ", parts);
        }
    }

    public record PersonalFileCriteria(
            boolean filtered,
            LocalDate fromDate,
            LocalDate toDateExclusive,
            String dateLabel,
            String fileType,
            String fileTypeLabel,
            String invalidDateRaw,
            List<String> unsupportedCriteria
    ) {}

    // Never include ambiguous business abbreviations like "dn" (doanh nghiệp) as a city alias.
    private static final Map<String, List<String>> CITY_ALIASES = new LinkedHashMap<>();
    static {
        CITY_ALIASES.put("ha noi", List.of("ha noi", "tp ha noi", "thanh pho ha noi", "o hn", "tai hn", "tp hn", "thanh pho hn"));
        CITY_ALIASES.put("ho chi minh", List.of("ho chi minh", "tp ho chi minh", "tp hcm", "tphcm", "hcm", "sai gon"));
        CITY_ALIASES.put("da nang", List.of("da nang", "tp da nang", "thanh pho da nang"));
        CITY_ALIASES.put("hai phong", List.of("hai phong", "tp hai phong", "thanh pho hai phong"));
        CITY_ALIASES.put("can tho", List.of("can tho", "tp can tho", "thanh pho can tho"));
    }

    private static final Map<String, List<String>> ADDRESS_MATCH_ALIASES = Map.of(
            "ha noi", List.of("ha noi", "tp ha noi", "thanh pho ha noi", "hn"),
            "ho chi minh", List.of("ho chi minh", "tp ho chi minh", "tp hcm", "tphcm", "hcm", "sai gon"),
            "da nang", List.of("da nang", "tp da nang", "thanh pho da nang"),
            "hai phong", List.of("hai phong", "tp hai phong", "thanh pho hai phong"),
            "can tho", List.of("can tho", "tp can tho", "thanh pho can tho")
    );

    private static final Map<String, String> CITY_LABELS = Map.of(
            "ha noi", "Hà Nội",
            "ho chi minh", "TP. Hồ Chí Minh",
            "da nang", "Đà Nẵng",
            "hai phong", "Hải Phòng",
            "can tho", "Cần Thơ"
    );

    private static final Pattern LOCATION_AFTER = Pattern.compile(
            "\\b(?:o|tai|dia chi|thuoc|tinh|thanh pho)\\s+([\\p{L}0-9\\s]{2,40}?)(?:\\s+(?:va|ma|nhung|dang|con|ngung|tam|da|khong|ko|nhi|nhe|vay|the|nao|la|duoc|chua|hoat dong|bi loi)|[?.,!]|$)"
    );
    private static final Pattern EXPLICIT_DATE = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}))?\\b");

    private static final Pattern UNSUPPORTED_BIZ_CRITERIA = Pattern.compile(
            "\\b(nganh nghe|linh vuc|von dieu le|von|nguoi dai dien|giam doc|ngay thanh lap|thanh lap nam|quy mo|doanh thu|chi nhanh)\\b"
    );
    private static final Pattern UNSUPPORTED_FILE_CRITERIA = Pattern.compile(
            "\\b(thu muc|folder|dung luong|kich thuoc|lon hon|nho hon|nam nay|nam ngoai|thang truoc|tuan truoc)\\b"
    );

    private ConversationFilterTool() {}

    public static BusinessFilter parseBusinessFilter(String question) {
        String q = AiKnowledgeService.fold(question);
        boolean onlyErrors = q.matches(".*\\b(loi|that bai|khong tra duoc|khong tim thay|bi loi)\\b.*");

        String statusKey = null;
        String statusLabel = null;
        if (q.matches(".*\\b(ngung hoat dong|tam ngung|da dong|nghi|giai the)\\b.*")) {
            statusKey = "ngung";
            statusLabel = "trạng thái ngừng/tạm ngừng";
        } else if (q.matches(".*\\b(dang hoat dong|con hoat dong|hoat dong binh thuong)\\b.*")) {
            statusKey = "dang hoat dong";
            statusLabel = "trạng thái đang hoạt động";
        }

        String addressKey = null;
        String addressLabel = null;
        for (var entry : CITY_ALIASES.entrySet()) {
            for (String alias : entry.getValue()) {
                if (Pattern.compile("\\b" + Pattern.quote(alias) + "\\b").matcher(q).find()) {
                    addressKey = entry.getKey();
                    addressLabel = "địa chỉ tại " + CITY_LABELS.getOrDefault(addressKey, addressKey);
                    break;
                }
            }
            if (addressKey != null) break;
        }
        if (addressKey == null) {
            Matcher m = LOCATION_AFTER.matcher(q);
            if (m.find()) {
                String raw = m.group(1).strip();
                if (!raw.isBlank() && !Set.of("dau", "day", "tren", "so do", "danh sach").contains(raw)) {
                    addressKey = raw;
                    addressLabel = "địa chỉ chứa \"" + raw + "\"";
                }
            }
        }

        List<String> unsupported = new ArrayList<>();
        Matcher um = UNSUPPORTED_BIZ_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }

        if (!onlyErrors && addressKey == null && statusKey == null && unsupported.isEmpty()) {
            return null;
        }
        return new BusinessFilter(onlyErrors, addressKey, addressLabel, statusKey, statusLabel, unsupported);
    }

    public static boolean matchesLocation(BusinessRow row, String addressKey) {
        String addr = " " + AiKnowledgeService.fold(row.address()) + " ";
        List<String> aliases = ADDRESS_MATCH_ALIASES.getOrDefault(addressKey, List.of(addressKey));
        for (String alias : aliases) {
            if (addr.contains(" " + alias + " ") || (alias.length() >= 4 && addr.contains(alias))) {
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
        String invalidDateRaw = null;

        Matcher dm = EXPLICIT_DATE.matcher(question);
        if (dm.find()) {
            String raw = dm.group(0);
            int day = Integer.parseInt(dm.group(1));
            int month = Integer.parseInt(dm.group(2));
            int year = dm.group(3) != null ? Integer.parseInt(dm.group(3)) : todayVn.getYear();
            try {
                LocalDate parsed = LocalDate.of(year, month, day);
                from = parsed;
                to = parsed.plusDays(1);
                dateLabel = "ngày " + parsed.format(DATE_VN);
            } catch (Exception ex) {
                invalidDateRaw = raw;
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

        List<String> unsupported = new ArrayList<>();
        Matcher um = UNSUPPORTED_FILE_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }

        boolean filtered = from != null || fileType != null || invalidDateRaw != null || !unsupported.isEmpty();
        return new PersonalFileCriteria(filtered, from, to, dateLabel, fileType, fileTypeLabel, invalidDateRaw, unsupported);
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
        boolean refersSet = Pattern.compile("\\b(trong so do|trong danh sach|danh sach tren|so tren|cac cong ty do|nhung cong ty do|cac dn do|cac dn|dn nao|vua tra|moi tra|cong ty nao|doanh nghiep nao|ma nao)\\b")
                .matcher(q).find();
        boolean hasFilter = Pattern.compile("\\b(ha noi|o hn|tai hn|tp hn|ho chi minh|hcm|tphcm|sai gon|da nang|hai phong|can tho|dia chi|tinh|thanh pho|hoat dong|ngung|tam ngung|loi|that bai|loc|nganh nghe|von|giam doc|nguoi dai dien)\\b")
                .matcher(q).find()
                || LOCATION_AFTER.matcher(q).find();
        return refersSet && hasFilter;
    }
}
