package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic local parsers and formatters for Wave 2:
 * - D2.1: Multi-condition business filters (AND/OR addresses, status, errors, missing-data reporting)
 * - D2.2: Personal file statistics (date ranges, multi file types, invalid dates, unsupported criteria)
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
            boolean useRootSet,
            List<String> addressKeys,
            List<String> addressLabels,
            String statusKey,
            String statusLabel,
            List<String> unsupportedCriteria
    ) {
        public boolean hasLocationFilter() {
            return addressKeys != null && !addressKeys.isEmpty();
        }

        public boolean hasStatusFilter() {
            return statusKey != null && !statusKey.isBlank();
        }

        public boolean hasAnySupportedCondition() {
            return onlyErrors || hasLocationFilter() || hasStatusFilter();
        }

        public String describe() {
            List<String> parts = new ArrayList<>();
            if (onlyErrors) parts.add("mã tra cứu lỗi");
            if (hasLocationFilter()) {
                parts.add("địa chỉ tại " + String.join(" hoặc ", addressLabels));
            }
            if (hasStatusFilter()) parts.add(statusLabel);
            return String.join(" và ", parts);
        }
    }

    public record PersonalFileCriteria(
            boolean filtered,
            LocalDate fromDate,
            LocalDate toDateExclusive,
            String dateLabel,
            List<String> fileTypes,
            List<String> fileTypeLabels,
            String invalidDateRaw,
            List<String> unsupportedCriteria
    ) {
        public boolean hasFileTypeFilter() {
            return fileTypes != null && !fileTypes.isEmpty();
        }

        public String describeTypes() {
            if (!hasFileTypeFilter()) return "tệp";
            return "tệp " + String.join(" / ", fileTypeLabels);
        }
    }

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

    private record FileTypeRule(String code, String label, Pattern pattern, String sql) {}

    private static final List<FileTypeRule> FILE_TYPE_RULES = List.of(
            new FileTypeRule("PDF", "PDF", Pattern.compile("\\bpdf\\b"),
                    "(LOWER(mime) = 'application/pdf' OR LOWER(name) LIKE '%.pdf')"),
            new FileTypeRule("WORD", "Word", Pattern.compile("\\b(word|docx|doc)\\b"),
                    "(LOWER(mime) LIKE '%word%' OR LOWER(name) LIKE '%.doc' OR LOWER(name) LIKE '%.docx')"),
            new FileTypeRule("EXCEL", "Excel", Pattern.compile("\\b(excel|xlsx|xls|csv)\\b"),
                    "(LOWER(mime) LIKE '%spreadsheet%' OR LOWER(mime) LIKE '%excel%' OR LOWER(mime) = 'text/csv' OR LOWER(name) LIKE '%.xls' OR LOWER(name) LIKE '%.xlsx' OR LOWER(name) LIKE '%.csv')"),
            new FileTypeRule("IMAGE", "ảnh", Pattern.compile("\\b(anh|hinh anh|image|png|jpg|jpeg|webp|gif)\\b"),
                    "(LOWER(mime) LIKE 'image/%' OR LOWER(name) ~ '\\.(png|jpe?g|webp|gif)$')"),
            new FileTypeRule("ARCHIVE", "tệp nén", Pattern.compile("\\b(zip|rar|7z)\\b"),
                    "(LOWER(mime) LIKE '%zip%' OR LOWER(mime) LIKE '%rar%' OR LOWER(name) ~ '\\.(zip|rar|7z)$')"),
            new FileTypeRule("VIDEO", "video/MP4", Pattern.compile("\\b(mp4|video|mov|avi|mkv|webm)\\b"),
                    "(LOWER(mime) LIKE 'video/%' OR LOWER(name) ~ '\\.(mp4|mov|avi|mkv|webm)$')"),
            new FileTypeRule("AUDIO", "âm thanh", Pattern.compile("\\b(mp3|wav|m4a|audio)\\b"),
                    "(LOWER(mime) LIKE 'audio/%' OR LOWER(name) ~ '\\.(mp3|wav|m4a)$')"),
            new FileTypeRule("PPT", "PowerPoint", Pattern.compile("\\b(pptx|ppt|powerpoint|slide)\\b"),
                    "(LOWER(mime) LIKE '%presentation%' OR LOWER(mime) LIKE '%powerpoint%' OR LOWER(name) ~ '\\.(ppt|pptx)$')"),
            new FileTypeRule("TEXT", "văn bản TXT/MD", Pattern.compile("\\b(txt|md|markdown|json|xml)\\b"),
                    "(LOWER(mime) LIKE 'text/%' OR LOWER(mime) IN ('application/json','application/xml') OR LOWER(name) ~ '\\.(txt|md|json|xml)$')")
    );

    private static final Pattern LOCATION_AFTER = Pattern.compile(
            "\\b(?:o|tai|dia chi|thuoc|tinh|thanh pho)\\s+([\\p{L}0-9\\s]{2,40}?)(?:\\s+(?:hoac|hay|va|ma|nhung|dang|con|ngung|tam|da|khong|ko|nhi|nhe|vay|the|nao|la|duoc|chua|hoat dong|bi loi|loi tra cuu)|[?.,!]|$)"
    );
    private static final Pattern EXPLICIT_DATE = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}))?\\b");
    private static final Pattern ROOT_SET_PHRASE = Pattern.compile(
            "\\b(danh sach goc|toan bo danh sach|tat ca danh sach|tu dau|ban dau)\\b"
    );
    private static final Pattern UNSUPPORTED_BIZ_CRITERIA = Pattern.compile(
            "\\b(nganh nghe|linh vuc|von dieu le|von|nguoi dai dien|giam doc|ngay thanh lap|thanh lap nam|quy mo|doanh thu|chi nhanh)\\b"
    );
    private static final Pattern UNSUPPORTED_FILE_CRITERIA = Pattern.compile(
            "\\b(thu muc|folder|dung luong|kich thuoc|lon hon|nho hon|nam nay|nam ngoai|thang truoc|tuan truoc)\\b"
    );
    private static final Pattern UNKNOWN_FILE_EXT_AFTER_WORD = Pattern.compile(
            "\\b(?:file|tep|tap tin)\\s+(?:dinh dang\\s+)?\\.?([a-z][a-z0-9]{1,5})\\b"
    );
    private static final Set<String> NON_EXTENSION_WORDS = Set.of(
            "nao", "nay", "kia", "moi", "cu", "da", "tam", "lon", "nho", "cua", "cho", "va", "hoac",
            "hay", "co", "khong", "hom", "ngay", "tuan", "thang", "nam", "trong", "tren", "duoi",
            "o", "tai", "roi", "het", "duoc", "bi", "xoa", "luu", "len", "den", "tu", "bao",
            "nhieu", "may", "can", "muon", "tim", "xem", "dem", "rieng", "chung", "noi", "bo"
    );

    private ConversationFilterTool() {}

    public static BusinessFilter parseBusinessFilter(String question) {
        String q = AiKnowledgeService.fold(question);
        boolean onlyErrors = q.matches(".*\\b(loi|that bai|khong tra duoc|khong tim thay|bi loi|loi tra cuu)\\b.*");
        boolean useRootSet = ROOT_SET_PHRASE.matcher(q).find();

        String statusKey = null;
        String statusLabel = null;
        if (q.matches(".*\\b(ngung hoat dong|tam ngung|da dong|nghi|giai the)\\b.*")) {
            statusKey = "ngung";
            statusLabel = "trạng thái ngừng/tạm ngừng";
        } else if (q.matches(".*\\b(dang hoat dong|con hoat dong|hoat dong binh thuong)\\b.*")) {
            statusKey = "dang hoat dong";
            statusLabel = "trạng thái đang hoạt động";
        }

        List<String> addressKeys = new ArrayList<>();
        List<String> addressLabels = new ArrayList<>();
        for (var entry : CITY_ALIASES.entrySet()) {
            for (String alias : entry.getValue()) {
                if (Pattern.compile("\\b" + Pattern.quote(alias) + "\\b").matcher(q).find()) {
                    if (!addressKeys.contains(entry.getKey())) {
                        addressKeys.add(entry.getKey());
                        addressLabels.add(CITY_LABELS.getOrDefault(entry.getKey(), entry.getKey()));
                    }
                    break;
                }
            }
        }
        if (addressKeys.isEmpty()) {
            Matcher m = LOCATION_AFTER.matcher(q);
            while (m.find()) {
                String raw = m.group(1).strip();
                if (!raw.isBlank() && !Set.of("dau", "day", "tren", "so do", "danh sach").contains(raw)) {
                    if (!addressKeys.contains(raw)) {
                        addressKeys.add(raw);
                        addressLabels.add(raw);
                    }
                }
            }
        }

        List<String> unsupported = new ArrayList<>();
        Matcher um = UNSUPPORTED_BIZ_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }

        if (!onlyErrors && addressKeys.isEmpty() && statusKey == null && unsupported.isEmpty()) {
            return null;
        }
        return new BusinessFilter(onlyErrors, useRootSet, addressKeys, addressLabels, statusKey, statusLabel, unsupported);
    }

    public static boolean matchesAnyLocation(BusinessRow row, List<String> addressKeys) {
        for (String key : addressKeys) {
            if (matchesLocation(row, key)) return true;
        }
        return false;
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
        List<String> unsupported = new ArrayList<>();

        // Parse ALL explicit dates to support ranges like "từ 01/12 đến 21/12" or "từ 01/12/2026 đến 21/12/2026".
        record RawDate(String raw, int day, int month, Integer year) {}
        List<RawDate> rawDates = new ArrayList<>();
        Matcher dm = EXPLICIT_DATE.matcher(question);
        while (dm.find()) {
            rawDates.add(new RawDate(
                    dm.group(0),
                    Integer.parseInt(dm.group(1)),
                    Integer.parseInt(dm.group(2)),
                    dm.group(3) != null ? Integer.parseInt(dm.group(3)) : null
            ));
        }

        if (!rawDates.isEmpty()) {
            if (rawDates.size() > 2) {
                unsupported.add("nhiều hơn 2 mốc ngày trong một câu");
            } else {
                int fallbackYear = rawDates.stream()
                        .map(RawDate::year)
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(todayVn.getYear());
                List<LocalDate> parsed = new ArrayList<>();
                for (RawDate rd : rawDates) {
                    int year = rd.year() != null ? rd.year() : fallbackYear;
                    try {
                        parsed.add(LocalDate.of(year, rd.month(), rd.day()));
                    } catch (Exception ex) {
                        invalidDateRaw = rd.raw();
                        break;
                    }
                }
                if (invalidDateRaw == null && parsed.size() == 1) {
                    from = parsed.get(0);
                    to = parsed.get(0).plusDays(1);
                    dateLabel = "ngày " + from.format(DATE_VN);
                } else if (invalidDateRaw == null && parsed.size() == 2) {
                    LocalDate start = parsed.get(0);
                    LocalDate end = parsed.get(1);
                    if (end.isBefore(start)) {
                        invalidDateRaw = rawDates.get(0).raw() + " – " + rawDates.get(1).raw();
                    } else {
                        from = start;
                        to = end.plusDays(1);
                        dateLabel = "từ " + start.format(DATE_VN) + " đến " + end.format(DATE_VN);
                    }
                }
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

        List<String> fileTypes = new ArrayList<>();
        List<String> fileTypeLabels = new ArrayList<>();
        Set<String> knownExtTokens = new HashSet<>();
        for (FileTypeRule rule : FILE_TYPE_RULES) {
            if (rule.pattern().matcher(q).find()) {
                fileTypes.add(rule.code());
                fileTypeLabels.add(rule.label());
            }
        }
        knownExtTokens.addAll(Set.of(
                "pdf", "word", "doc", "docx", "excel", "xls", "xlsx", "csv",
                "anh", "image", "png", "jpg", "jpeg", "webp", "gif",
                "zip", "rar", "7z", "nen",
                "mp4", "video", "mov", "avi", "mkv", "webm",
                "mp3", "wav", "m4a", "audio",
                "ppt", "pptx", "powerpoint", "slide",
                "txt", "md", "markdown", "json", "xml"
        ));

        Matcher extMatcher = UNKNOWN_FILE_EXT_AFTER_WORD.matcher(q);
        while (extMatcher.find()) {
            String ext = extMatcher.group(1);
            if (!knownExtTokens.contains(ext) && !NON_EXTENSION_WORDS.contains(ext)) {
                String label = "định dạng ." + ext;
                if (!unsupported.contains(label)) unsupported.add(label);
            }
        }

        Matcher um = UNSUPPORTED_FILE_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }

        boolean filtered = from != null || !fileTypes.isEmpty() || invalidDateRaw != null || !unsupported.isEmpty();
        return new PersonalFileCriteria(filtered, from, to, dateLabel, fileTypes, fileTypeLabels, invalidDateRaw, unsupported);
    }

    public static String fileTypesSqlCondition(List<String> fileTypes) {
        if (fileTypes == null || fileTypes.isEmpty()) return "TRUE";
        List<String> parts = new ArrayList<>();
        for (String code : fileTypes) {
            for (FileTypeRule rule : FILE_TYPE_RULES) {
                if (rule.code().equals(code)) {
                    parts.add(rule.sql());
                    break;
                }
            }
        }
        return parts.isEmpty() ? "TRUE" : "(" + String.join(" OR ", parts) + ")";
    }

    /** Backwards-compatible single-type helper for existing callers/tests. */
    public static String fileTypeSqlCondition(String fileType) {
        return fileType == null ? "TRUE" : fileTypesSqlCondition(List.of(fileType));
    }

    public static boolean isBusinessFollowUpQuestion(String question) {
        String q = AiKnowledgeService.fold(question);
        boolean refersSet = Pattern.compile("\\b(trong so do|trong danh sach|danh sach tren|danh sach goc|toan bo danh sach|so tren|cac cong ty do|nhung cong ty do|cac dn do|cac dn|dn nao|vua tra|moi tra|cong ty nao|doanh nghiep nao|ma nao)\\b")
                .matcher(q).find();
        boolean hasFilter = Pattern.compile("\\b(ha noi|o hn|tai hn|tp hn|ho chi minh|hcm|tphcm|sai gon|da nang|hai phong|can tho|dia chi|tinh|thanh pho|hoat dong|ngung|tam ngung|loi|that bai|loc|nganh nghe|von|giam doc|nguoi dai dien)\\b")
                .matcher(q).find()
                || LOCATION_AFTER.matcher(q).find();
        return refersSet && hasFilter;
    }
}
