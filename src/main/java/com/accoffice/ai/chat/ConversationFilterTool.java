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
 * - D2.1: Multi-condition business filters (AND/OR addresses, NOT exclusions, status, errors, missing-data reporting)
 * - D2.2: Personal file statistics (date ranges, exact extensions vs groups, NOT exclusions, invalid dates, unsupported criteria)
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
            boolean countOnly,
            boolean listRoot,
            List<String> includeAddressKeys,
            List<String> includeAddressLabels,
            List<String> excludeAddressKeys,
            List<String> excludeAddressLabels,
            String includeStatusKey,
            String includeStatusLabel,
            String excludeStatusKey,
            String excludeStatusLabel,
            List<String> unsupportedCriteria
    ) {
        public boolean hasIncludeLocationFilter() {
            return includeAddressKeys != null && !includeAddressKeys.isEmpty();
        }

        public boolean hasExcludeLocationFilter() {
            return excludeAddressKeys != null && !excludeAddressKeys.isEmpty();
        }

        public boolean hasLocationFilter() {
            return hasIncludeLocationFilter() || hasExcludeLocationFilter();
        }

        public boolean hasIncludeStatusFilter() {
            return includeStatusKey != null && !includeStatusKey.isBlank();
        }

        public boolean hasExcludeStatusFilter() {
            return excludeStatusKey != null && !excludeStatusKey.isBlank();
        }

        public boolean hasStatusFilter() {
            return hasIncludeStatusFilter() || hasExcludeStatusFilter();
        }

        public boolean hasAnySupportedCondition() {
            return onlyErrors || countOnly || listRoot || hasLocationFilter() || hasStatusFilter();
        }

        public String describe() {
            List<String> parts = new ArrayList<>();
            if (onlyErrors) parts.add("mã tra cứu lỗi");
            if (hasIncludeLocationFilter()) {
                parts.add("địa chỉ tại " + String.join(" hoặc ", includeAddressLabels));
            }
            if (hasExcludeLocationFilter()) {
                parts.add("không ở " + String.join(" hoặc ", excludeAddressLabels));
            }
            if (hasIncludeStatusFilter()) {
                parts.add(includeStatusLabel);
            }
            if (hasExcludeStatusFilter()) {
                parts.add("không thuộc " + excludeStatusLabel);
            }
            return String.join(" và ", parts);
        }
    }

    public record PersonalFileCriteria(
            boolean filtered,
            LocalDate fromDate,
            LocalDate toDateExclusive,
            String dateLabel,
            List<String> includeFileTypes,
            List<String> includeFileTypeLabels,
            List<String> excludeFileTypes,
            List<String> excludeFileTypeLabels,
            String invalidDateRaw,
            List<String> unsupportedCriteria
    ) {
        public boolean hasFileTypeFilter() {
            return (includeFileTypes != null && !includeFileTypes.isEmpty())
                    || (excludeFileTypes != null && !excludeFileTypes.isEmpty());
        }

        /** Combined list of all referenced type codes (for routing checks). */
        public List<String> fileTypes() {
            List<String> all = new ArrayList<>();
            if (includeFileTypes != null) all.addAll(includeFileTypes);
            if (excludeFileTypes != null) all.addAll(excludeFileTypes);
            return all;
        }

        public String describeTypes() {
            boolean hasInc = includeFileTypes != null && !includeFileTypes.isEmpty();
            boolean hasExc = excludeFileTypes != null && !excludeFileTypes.isEmpty();
            if (!hasInc && !hasExc) return "tệp";
            if (hasInc && !hasExc) return "tệp " + String.join(" / ", includeFileTypeLabels);
            if (!hasInc) return "tệp không phải " + String.join(" / ", excludeFileTypeLabels);
            return "tệp " + String.join(" / ", includeFileTypeLabels)
                    + " không phải " + String.join(" / ", excludeFileTypeLabels);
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

    private record FileTypeRule(String code, String label, Pattern pattern, String sql, boolean isGroup) {}

    // Exact extensions are separated from broad groups so asking "MP4" never counts "MOV"
    // and asking "JPG" never counts "PNG".
    private static final List<FileTypeRule> FILE_TYPE_RULES = List.of(
            // Exact extensions
            new FileTypeRule("PDF", "PDF", Pattern.compile("\\bpdf\\b"),
                    "(LOWER(mime) = 'application/pdf' OR LOWER(name) LIKE '%.pdf')", false),
            new FileTypeRule("DOCX", "DOCX", Pattern.compile("\\bdocx\\b"),
                    "(LOWER(mime) = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' OR LOWER(name) LIKE '%.docx')", false),
            new FileTypeRule("DOC", "DOC", Pattern.compile("\\bdoc\\b"),
                    "(LOWER(mime) = 'application/msword' OR LOWER(name) LIKE '%.doc')", false),
            new FileTypeRule("XLSX", "XLSX", Pattern.compile("\\bxlsx\\b"),
                    "(LOWER(mime) = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' OR LOWER(name) LIKE '%.xlsx')", false),
            new FileTypeRule("XLS", "XLS", Pattern.compile("\\bxls\\b"),
                    "(LOWER(mime) = 'application/vnd.ms-excel' OR LOWER(name) LIKE '%.xls')", false),
            new FileTypeRule("CSV", "CSV", Pattern.compile("\\bcsv\\b"),
                    "(LOWER(mime) = 'text/csv' OR LOWER(name) LIKE '%.csv')", false),
            new FileTypeRule("PPTX", "PPTX", Pattern.compile("\\bpptx\\b"),
                    "(LOWER(mime) = 'application/vnd.openxmlformats-officedocument.presentationml.presentation' OR LOWER(name) LIKE '%.pptx')", false),
            new FileTypeRule("PPT", "PPT", Pattern.compile("\\bppt\\b"),
                    "(LOWER(mime) = 'application/vnd.ms-powerpoint' OR LOWER(name) LIKE '%.ppt')", false),
            new FileTypeRule("PNG", "PNG", Pattern.compile("\\bpng\\b"),
                    "(LOWER(mime) = 'image/png' OR LOWER(name) LIKE '%.png')", false),
            new FileTypeRule("JPG", "JPG/JPEG", Pattern.compile("\\b(jpg|jpeg)\\b"),
                    "(LOWER(mime) = 'image/jpeg' OR LOWER(name) ~ '\\.(jpe?g)$')", false),
            new FileTypeRule("WEBP", "WEBP", Pattern.compile("\\bwebp\\b"),
                    "(LOWER(mime) = 'image/webp' OR LOWER(name) LIKE '%.webp')", false),
            new FileTypeRule("GIF", "GIF", Pattern.compile("\\bgif\\b"),
                    "(LOWER(mime) = 'image/gif' OR LOWER(name) LIKE '%.gif')", false),
            new FileTypeRule("MP4", "MP4", Pattern.compile("\\bmp4\\b"),
                    "(LOWER(mime) = 'video/mp4' OR LOWER(name) LIKE '%.mp4')", false),
            new FileTypeRule("MOV", "MOV", Pattern.compile("\\bmov\\b"),
                    "(LOWER(mime) = 'video/quicktime' OR LOWER(name) LIKE '%.mov')", false),
            new FileTypeRule("AVI", "AVI", Pattern.compile("\\bavi\\b"),
                    "(LOWER(mime) = 'video/x-msvideo' OR LOWER(name) LIKE '%.avi')", false),
            new FileTypeRule("MKV", "MKV", Pattern.compile("\\bmkv\\b"),
                    "(LOWER(mime) = 'video/x-matroska' OR LOWER(name) LIKE '%.mkv')", false),
            new FileTypeRule("WEBM", "WEBM", Pattern.compile("\\bwebm\\b"),
                    "(LOWER(mime) = 'video/webm' OR LOWER(name) LIKE '%.webm')", false),
            new FileTypeRule("MP3", "MP3", Pattern.compile("\\bmp3\\b"),
                    "(LOWER(mime) = 'audio/mpeg' OR LOWER(name) LIKE '%.mp3')", false),
            new FileTypeRule("WAV", "WAV", Pattern.compile("\\bwav\\b"),
                    "(LOWER(mime) = 'audio/wav' OR LOWER(name) LIKE '%.wav')", false),
            new FileTypeRule("M4A", "M4A", Pattern.compile("\\bm4a\\b"),
                    "(LOWER(mime) = 'audio/mp4' OR LOWER(name) LIKE '%.m4a')", false),
            new FileTypeRule("ZIP", "ZIP", Pattern.compile("\\bzip\\b"),
                    "(LOWER(mime) = 'application/zip' OR LOWER(name) LIKE '%.zip')", false),
            new FileTypeRule("RAR", "RAR", Pattern.compile("\\brar\\b"),
                    "(LOWER(mime) IN ('application/x-rar-compressed','application/vnd.rar') OR LOWER(name) LIKE '%.rar')", false),
            new FileTypeRule("7Z", "7Z", Pattern.compile("\\b7z\\b"),
                    "(LOWER(mime) = 'application/x-7z-compressed' OR LOWER(name) LIKE '%.7z')", false),
            new FileTypeRule("TXT", "TXT", Pattern.compile("\\btxt\\b"),
                    "(LOWER(mime) = 'text/plain' OR LOWER(name) LIKE '%.txt')", false),
            new FileTypeRule("MD", "MD", Pattern.compile("\\b(md|markdown)\\b"),
                    "(LOWER(mime) = 'text/markdown' OR LOWER(name) LIKE '%.md')", false),
            new FileTypeRule("JSON", "JSON", Pattern.compile("\\bjson\\b"),
                    "(LOWER(mime) = 'application/json' OR LOWER(name) LIKE '%.json')", false),
            new FileTypeRule("XML", "XML", Pattern.compile("\\bxml\\b"),
                    "(LOWER(mime) IN ('application/xml','text/xml') OR LOWER(name) LIKE '%.xml')", false),
            // Broad groups (only matched when the group word itself is present)
            new FileTypeRule("WORD", "Word", Pattern.compile("\\bword\\b"),
                    "(LOWER(mime) LIKE '%word%' OR LOWER(name) ~ '\\.(doc|docx)$')", true),
            new FileTypeRule("EXCEL", "Excel", Pattern.compile("\\bexcel\\b"),
                    "(LOWER(mime) LIKE '%spreadsheet%' OR LOWER(mime) LIKE '%excel%' OR LOWER(mime) = 'text/csv' OR LOWER(name) ~ '\\.(xls|xlsx|csv)$')", true),
            new FileTypeRule("PPT_GROUP", "PowerPoint", Pattern.compile("\\b(powerpoint|slide)\\b"),
                    "(LOWER(mime) LIKE '%presentation%' OR LOWER(mime) LIKE '%powerpoint%' OR LOWER(name) ~ '\\.(ppt|pptx)$')", true),
            new FileTypeRule("IMAGE", "ảnh", Pattern.compile("\\b(anh|hinh anh|image)\\b"),
                    "(LOWER(mime) LIKE 'image/%' OR LOWER(name) ~ '\\.(png|jpe?g|webp|gif)$')", true),
            new FileTypeRule("VIDEO", "video", Pattern.compile("\\bvideo\\b"),
                    "(LOWER(mime) LIKE 'video/%' OR LOWER(name) ~ '\\.(mp4|mov|avi|mkv|webm)$')", true),
            new FileTypeRule("AUDIO", "âm thanh", Pattern.compile("\\b(am thanh|audio)\\b"),
                    "(LOWER(mime) LIKE 'audio/%' OR LOWER(name) ~ '\\.(mp3|wav|m4a)$')", true),
            new FileTypeRule("ARCHIVE", "tệp nén", Pattern.compile("\\b(tep nen|file nen)\\b"),
                    "(LOWER(mime) LIKE '%zip%' OR LOWER(mime) LIKE '%rar%' OR LOWER(name) ~ '\\.(zip|rar|7z)$')", true)
    );

    private static final Pattern LOCATION_CLAUSE = Pattern.compile(
            "\\b(?:o|tai(?!\\s+khoan\\b)|dia chi|thuoc|tinh|thanh pho)\\s+(.+?)(?=\\s+(?:ma|nhung|dang|con|ngung|tam ngung|da dong|da ngung|khong|ko|nhi|nhe|vay|the|nao|la|duoc|chua|hoat dong|bi loi|loi tra cuu|that bai|loi)\\b|[?.!]|$)"
    );
    private static final Pattern EXPLICIT_DATE = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}))?\\b");
    private static final Pattern ROOT_SET_PHRASE = Pattern.compile(
            "\\b(danh sach goc|toan bo danh sach|tat ca danh sach|tu dau|ban dau)\\b"
    );
    private static final Pattern ROOT_RESET_PHRASE = Pattern.compile(
            "\\b(?:quay|tro) ve danh sach goc\\b"
    );
    private static final Pattern BUSINESS_COUNT_QUESTION = Pattern.compile(
            "\\b(?:bao nhieu|may|so luong|tong so) (?:cong ty|doanh nghiep|don vi|dn)\\b"
    );
    private static final Pattern IMPLICIT_BUSINESS_REFERENCE = Pattern.compile(
            "\\b(?:(?:nhung|cac) (?:thang|ben|don vi) nao|(?:bo|loai|loai bo) (?:may |nhung |cac )?(?:thang|ben|don vi|cong ty|doanh nghiep) (?:da |tam )?ngung|"
                    + "^(?:con |hien con |vay con )?(?:bao nhieu|may) (?:cong ty|doanh nghiep|don vi|dn)|quay ve danh sach goc|tro ve danh sach goc)\\b"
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
    private static final Pattern FILE_EXCLUDE_TRIGGER = Pattern.compile(
            "\\b(?:khong phai la|khong phai|khong thuoc|khong la|ngoai tru|loai tru|loai bo|bo qua|tru)\\b"
    );
    private static final Pattern FILE_INCLUDE_RESET = Pattern.compile(
            "\\b(?:chi lay|chi dem|chi tinh|ma la|nhung la|con lai la)\\b"
    );
    private static final Pattern LOCATION_EXCLUDE_TRIGGER = Pattern.compile(
            "\\b(?:khong phai o|khong phai tai|khong nam o|khong o|khong tai|khong thuoc|ngoai tru|loai tru|tru)\\b"
    );
    private static final Pattern LOCATION_INCLUDE_RESET = Pattern.compile(
            "(?:,\\s*|\\b(?:nhung|ma|con)\\s+)(?:o|tai)\\b"
    );
    private static final Pattern BIZ_STATUS_NEG_ACTIVE = Pattern.compile(
            "\\b(?:khong dang hoat dong|khong con hoat dong|khong hoat dong|khong phai dang hoat dong)\\b"
    );
    private static final Pattern BIZ_STATUS_NEG_STOPPED = Pattern.compile(
            "\\b(?:khong ngung hoat dong|khong tam ngung|khong bi dong)\\b"
    );
    private static final Pattern BIZ_STATUS_EXCLUDE_STOPPED = Pattern.compile(
            "\\b(?:bo|loai|loai bo|bo qua|loai tru|tru)\\b.*?\\b(?:ngung hoat dong|tam ngung|da dong|nghi|giai the)\\b"
    );
    private static final Pattern BIZ_STATUS_STOPPED = Pattern.compile(
            "\\b(?:ngung hoat dong|tam ngung|da dong|nghi|giai the)\\b"
    );
    private static final Pattern BIZ_STATUS_ACTIVE = Pattern.compile(
            "\\b(?:dang hoat dong|con hoat dong|hoat dong binh thuong)\\b"
    );
    private static final Set<String> NON_EXTENSION_WORDS = Set.of(
            "nao", "nay", "kia", "moi", "cu", "da", "tam", "lon", "nho", "cua", "cho", "va", "hoac",
            "hay", "co", "khong", "hom", "ngay", "tuan", "thang", "nam", "trong", "tren", "duoi",
            "o", "tai", "roi", "het", "duoc", "bi", "xoa", "luu", "len", "den", "tu", "bao",
            "nhieu", "may", "can", "muon", "tim", "xem", "dem", "rieng", "chung", "noi", "bo",
            "tru", "ngoai", "loai", "phai", "thuoc", "la", "khac", "chi", "lay", "tinh", "ma", "nhung"
    );
    private static final Set<String> LOCATION_STOP_VALUES = Set.of(
            "dau", "day", "tren", "so do", "danh sach", "danh sach goc", "ca hai", "tat ca"
    );

    private record PolaritySpan(boolean exclude, String text) {}
    private record PolaritySplit(List<PolaritySpan> spans, boolean sawExcludeTrigger) {}

    private static PolaritySplit splitByPolarity(String text, Pattern excludeTrigger, Pattern includeReset) {
        List<PolaritySpan> spans = new ArrayList<>();
        boolean sawExclude = false;
        boolean inExclude = false;
        int pos = 0;
        int len = text.length();
        while (pos < len) {
            Matcher em = excludeTrigger.matcher(text).region(pos, len);
            boolean hasExc = em.find();
            int excStart = hasExc ? em.start() : len;

            Matcher im = inExclude ? includeReset.matcher(text).region(pos, len) : null;
            boolean hasInc = im != null && im.find();
            int incStart = hasInc ? im.start() : len;

            if (!hasExc && !hasInc) {
                String tail = text.substring(pos).strip();
                if (!tail.isEmpty()) spans.add(new PolaritySpan(inExclude, tail));
                break;
            }
            if (hasExc && (!hasInc || excStart <= incStart)) {
                String before = text.substring(pos, excStart).strip();
                if (!before.isEmpty()) spans.add(new PolaritySpan(inExclude, before));
                sawExclude = true;
                inExclude = true;
                pos = em.end();
            } else {
                String before = text.substring(pos, incStart).strip();
                if (!before.isEmpty()) spans.add(new PolaritySpan(inExclude, before));
                inExclude = false;
                pos = im.end();
            }
        }
        return new PolaritySplit(spans, sawExclude);
    }

    // Vietnamese words like "trữ" (lưu trữ), "trú" (tạm trú), "trụ" (trụ sở) fold to "tru".
    // Preserve true exclusion "trừ" (or standalone unaccented "tru") while masking collisions.
    private static final Pattern NON_EXCLUDE_ACCENTED_TRU = Pattern.compile(
            "\\btr[úùủũụưứừửữự]\\b", Pattern.UNICODE_CASE
    );
    private static final Pattern UNACCENTED_TRU_BEFORE_NOUN = Pattern.compile(
            "\\b(luu|tam|cu)\\s+tru\\b"
    );
    private static final Pattern UNACCENTED_TRU_AFTER_NOUN = Pattern.compile(
            "\\btru\\s+(so)\\b"
    );
    private static final Pattern LEADING_LOCATION_PREFIX = Pattern.compile(
            "^(?:o|tai|dia chi|thuoc|tinh|thanh pho)\\s+"
    );
    private static final Pattern LOCATION_LIST_SEP = Pattern.compile(
            "\\s*(?:,|\\b(?:hoac|hay|va)\\b)\\s*"
    );

    private static String prepareForPolaritySplit(String rawText) {
        if (rawText == null || rawText.isBlank()) return "";
        String nfcLower = java.text.Normalizer.normalize(rawText, java.text.Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT);
        // Replace every accented tr+u-family word EXCEPT "trừ" with a non-colliding token.
        Matcher m = NON_EXCLUDE_ACCENTED_TRU.matcher(nfcLower);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String word = m.group(0);
            if ("trừ".equals(word)) {
                m.appendReplacement(sb, "trừ");
            } else {
                m.appendReplacement(sb, "trux");
            }
        }
        m.appendTail(sb);
        // Preserve commas across fold() so lists like "Bắc Ninh, Bình Dương hoặc Hà Nội" split accurately.
        String[] commaParts = sb.toString().split(",", -1);
        for (int i = 0; i < commaParts.length; i++) {
            commaParts[i] = AiKnowledgeService.fold(commaParts[i]);
        }
        String folded = String.join(" , ", commaParts);
        folded = UNACCENTED_TRU_BEFORE_NOUN.matcher(folded).replaceAll("$1 trux");
        folded = UNACCENTED_TRU_AFTER_NOUN.matcher(folded).replaceAll("trux $1");
        return folded;
    }

    private static void addUniqueLocation(String key, String label, List<String> keys, List<String> labels) {
        if (!keys.contains(key)) {
            keys.add(key);
            labels.add(label);
        }
    }

    private static String matchCityAlias(String part) {
        for (var entry : CITY_ALIASES.entrySet()) {
            for (String alias : entry.getValue()) {
                if (Pattern.compile("^" + Pattern.quote(alias) + "$").matcher(part).find()
                        || Pattern.compile("\\b" + Pattern.quote(alias) + "\\b").matcher(part).find()) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    private static void extractLocationsFromClause(String clause, List<String> keys, List<String> labels) {
        if (clause == null || clause.isBlank()) return;
        String[] parts = LOCATION_LIST_SEP.split(clause);
        for (String rawPart : parts) {
            String part = rawPart.strip();
            part = LEADING_LOCATION_PREFIX.matcher(part).replaceFirst("").strip();
            part = part.replaceFirst("[,?.;!]+$", "").strip();
            if (part.length() < 2 || part.length() > 40 || LOCATION_STOP_VALUES.contains(part)) continue;
            if (part.equals("trux") || part.equals("luu trux")) continue;
            String cityKey = matchCityAlias(part);
            if (cityKey != null) {
                addUniqueLocation(cityKey, CITY_LABELS.getOrDefault(cityKey, cityKey), keys, labels);
            } else {
                addUniqueLocation(part, part, keys, labels);
            }
        }
    }

    private static void extractLocations(String text, boolean isExcludeSpan, List<String> keys, List<String> labels) {
        if (text == null || text.isBlank()) return;
        // 1. Parse all structured location clauses (handles multiple locations in ANY order,
        //    both aliased cities and arbitrary provinces like "Bắc Ninh", "Bình Dương", etc.).
        Matcher m = LOCATION_CLAUSE.matcher(text);
        boolean foundClause = false;
        while (m.find()) {
            foundClause = true;
            extractLocationsFromClause(m.group(1), keys, labels);
        }
        // 2. For exclude spans like "không ở Hà Nội hoặc Bắc Ninh", the leading trigger
        //    "khong o" was already consumed by splitByPolarity, so parse the whole span directly.
        if (!foundClause && isExcludeSpan) {
            String candidate = text.replaceFirst("(?s)\\s+(?:bi loi|loi tra cuu|that bai|loi|nhung|ma|dang|con|ngung|tam ngung|da dong|da ngung)\\b.*$", "")
                    .replaceAll("[?.!;]+", " ").strip();
            extractLocationsFromClause(candidate, keys, labels);
        }
        // 3. Fallback: ensure any standalone city alias mentioned in the span is also captured.
        if (!foundClause && !isExcludeSpan) {
            for (var entry : CITY_ALIASES.entrySet()) {
                for (String alias : entry.getValue()) {
                    if (Pattern.compile("\\b" + Pattern.quote(alias) + "\\b").matcher(text).find()) {
                        addUniqueLocation(entry.getKey(), CITY_LABELS.getOrDefault(entry.getKey(), entry.getKey()), keys, labels);
                        break;
                    }
                }
            }
        }
    }

    private static void extractFileTypes(String text, List<String> codes, List<String> labels) {
        if (text == null || text.isBlank()) return;
        for (FileTypeRule rule : FILE_TYPE_RULES) {
            if (rule.pattern().matcher(text).find() && !codes.contains(rule.code())) {
                codes.add(rule.code());
                labels.add(rule.label());
            }
        }
    }

    private ConversationFilterTool() {}

    public static boolean hasExplicitDate(String rawText) {
        return rawText != null && EXPLICIT_DATE.matcher(rawText).find();
    }

    public static BusinessFilter parseBusinessFilter(String question) {
        String q = AiKnowledgeService.fold(question);
        boolean onlyErrors = q.matches(".*\\b(loi|that bai|khong tra duoc|khong tim thay|bi loi|loi tra cuu)\\b.*");
        boolean useRootSet = ROOT_SET_PHRASE.matcher(q).find();
        boolean listRoot = ROOT_RESET_PHRASE.matcher(q).find();
        boolean countOnly = BUSINESS_COUNT_QUESTION.matcher(q).find();

        String includeStatusKey = null;
        String includeStatusLabel = null;
        String excludeStatusKey = null;
        String excludeStatusLabel = null;

        String locText = prepareForPolaritySplit(question);
        if (BIZ_STATUS_NEG_ACTIVE.matcher(locText).find()) {
            excludeStatusKey = "dang hoat dong";
            excludeStatusLabel = "trạng thái đang hoạt động";
            locText = BIZ_STATUS_NEG_ACTIVE.matcher(locText).replaceAll(" , ");
        } else if (BIZ_STATUS_EXCLUDE_STOPPED.matcher(locText).find()) {
            excludeStatusKey = "ngung";
            excludeStatusLabel = "trạng thái ngừng/tạm ngừng";
            locText = BIZ_STATUS_EXCLUDE_STOPPED.matcher(locText).replaceAll(" , ");
        } else if (BIZ_STATUS_NEG_STOPPED.matcher(locText).find()) {
            excludeStatusKey = "ngung";
            excludeStatusLabel = "trạng thái ngừng/tạm ngừng";
            locText = BIZ_STATUS_NEG_STOPPED.matcher(locText).replaceAll(" , ");
        }
        if (BIZ_STATUS_STOPPED.matcher(locText).find()) {
            includeStatusKey = "ngung";
            includeStatusLabel = "trạng thái ngừng/tạm ngừng";
            locText = BIZ_STATUS_STOPPED.matcher(locText).replaceAll(" , ");
        } else if (BIZ_STATUS_ACTIVE.matcher(locText).find()) {
            includeStatusKey = "dang hoat dong";
            includeStatusLabel = "trạng thái đang hoạt động";
            locText = BIZ_STATUS_ACTIVE.matcher(locText).replaceAll(" , ");
        }

        List<String> includeAddressKeys = new ArrayList<>();
        List<String> includeAddressLabels = new ArrayList<>();
        List<String> excludeAddressKeys = new ArrayList<>();
        List<String> excludeAddressLabels = new ArrayList<>();

        PolaritySplit split = splitByPolarity(locText, LOCATION_EXCLUDE_TRIGGER, LOCATION_INCLUDE_RESET);
        for (PolaritySpan span : split.spans()) {
            if (span.exclude()) {
                extractLocations(span.text(), true, excludeAddressKeys, excludeAddressLabels);
            } else {
                extractLocations(span.text(), false, includeAddressKeys, includeAddressLabels);
            }
        }

        List<String> unsupported = new ArrayList<>();
        Matcher um = UNSUPPORTED_BIZ_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }
        if (split.sawExcludeTrigger() && excludeAddressKeys.isEmpty() && excludeStatusKey == null) {
            unsupported.add("điều kiện loại trừ chưa rõ");
        }
        for (String key : includeAddressKeys) {
            if (excludeAddressKeys.contains(key)) {
                unsupported.add("điều kiện vừa chọn vừa loại trừ cùng địa chỉ");
                break;
            }
        }
        if (includeStatusKey != null && includeStatusKey.equals(excludeStatusKey)) {
            unsupported.add("điều kiện vừa chọn vừa loại trừ cùng trạng thái");
        }

        if (!onlyErrors && includeAddressKeys.isEmpty() && excludeAddressKeys.isEmpty()
                && includeStatusKey == null && excludeStatusKey == null && unsupported.isEmpty()
                && !countOnly && !listRoot) {
            return null;
        }
        boolean plain = !onlyErrors && includeAddressKeys.isEmpty() && excludeAddressKeys.isEmpty()
                && includeStatusKey == null && excludeStatusKey == null;
        return new BusinessFilter(onlyErrors, useRootSet, countOnly && plain, listRoot && plain,
                includeAddressKeys, includeAddressLabels,
                excludeAddressKeys, excludeAddressLabels,
                includeStatusKey, includeStatusLabel,
                excludeStatusKey, excludeStatusLabel,
                unsupported);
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

        List<String> includeFileTypes = new ArrayList<>();
        List<String> includeFileTypeLabels = new ArrayList<>();
        List<String> excludeFileTypes = new ArrayList<>();
        List<String> excludeFileTypeLabels = new ArrayList<>();

        String polarityText = prepareForPolaritySplit(question);
        PolaritySplit split = splitByPolarity(polarityText, FILE_EXCLUDE_TRIGGER, FILE_INCLUDE_RESET);
        for (PolaritySpan span : split.spans()) {
            if (span.exclude()) {
                extractFileTypes(span.text(), excludeFileTypes, excludeFileTypeLabels);
            } else {
                extractFileTypes(span.text(), includeFileTypes, includeFileTypeLabels);
            }
        }

        Set<String> knownExtTokens = Set.of(
                "pdf", "word", "doc", "docx", "excel", "xls", "xlsx", "csv",
                "anh", "image", "png", "jpg", "jpeg", "webp", "gif",
                "zip", "rar", "7z", "nen",
                "mp4", "video", "mov", "avi", "mkv", "webm",
                "mp3", "wav", "m4a", "audio",
                "ppt", "pptx", "powerpoint", "slide",
                "txt", "md", "markdown", "json", "xml"
        );

        Matcher extMatcher = UNKNOWN_FILE_EXT_AFTER_WORD.matcher(q);
        while (extMatcher.find()) {
            String ext = extMatcher.group(1);
            if (!knownExtTokens.contains(ext) && !NON_EXTENSION_WORDS.contains(ext)) {
                String label = "định dạng ." + ext;
                if (!unsupported.contains(label)) unsupported.add(label);
            }
        }
        if (split.sawExcludeTrigger() && excludeFileTypes.isEmpty()) {
            // Check whether an unknown extension token follows the exclusion trigger
            boolean foundUnknown = false;
            for (PolaritySpan span : split.spans()) {
                if (!span.exclude()) continue;
                Matcher token = Pattern.compile("^\\.?([a-z][a-z0-9]{1,5})\\b").matcher(span.text());
                if (token.find()) {
                    String ext = token.group(1);
                    if (!knownExtTokens.contains(ext) && !NON_EXTENSION_WORDS.contains(ext)) {
                        String label = "định dạng ." + ext;
                        if (!unsupported.contains(label)) unsupported.add(label);
                        foundUnknown = true;
                    }
                }
            }
            if (!foundUnknown && !unsupported.contains("điều kiện loại trừ chưa rõ loại tệp")) {
                unsupported.add("điều kiện loại trừ chưa rõ loại tệp");
            }
        }
        for (String code : includeFileTypes) {
            if (excludeFileTypes.contains(code)) {
                unsupported.add("điều kiện vừa chọn vừa loại trừ cùng loại tệp");
                break;
            }
        }

        Matcher um = UNSUPPORTED_FILE_CRITERIA.matcher(q);
        while (um.find()) {
            String term = um.group(1);
            if (!unsupported.contains(term)) unsupported.add(term);
        }

        boolean filtered = from != null || !includeFileTypes.isEmpty() || !excludeFileTypes.isEmpty()
                || invalidDateRaw != null || !unsupported.isEmpty();
        return new PersonalFileCriteria(filtered, from, to, dateLabel,
                includeFileTypes, includeFileTypeLabels,
                excludeFileTypes, excludeFileTypeLabels,
                invalidDateRaw, unsupported);
    }

    public static String fileTypesSqlCondition(List<String> includeTypes, List<String> excludeTypes) {
        String inc = sqlUnion(includeTypes);
        String exc = sqlUnion(excludeTypes);
        if (inc == null && exc == null) return "TRUE";
        if (inc != null && exc == null) return inc;
        if (inc == null) return "(NOT " + exc + ")";
        return "(" + inc + " AND (NOT " + exc + "))";
    }

    private static String sqlUnion(List<String> fileTypes) {
        if (fileTypes == null || fileTypes.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        for (String code : fileTypes) {
            for (FileTypeRule rule : FILE_TYPE_RULES) {
                if (rule.code().equals(code)) {
                    parts.add(rule.sql());
                    break;
                }
            }
        }
        if (parts.isEmpty()) return null;
        return "(" + String.join(" OR ", parts) + ")";
    }

    public static String fileTypesSqlCondition(List<String> fileTypes) {
        return fileTypesSqlCondition(fileTypes, false);
    }

    public static String fileTypesSqlCondition(List<String> fileTypes, boolean negate) {
        return negate ? fileTypesSqlCondition(List.of(), fileTypes) : fileTypesSqlCondition(fileTypes, List.of());
    }

    /** Backwards-compatible single-type helper for existing callers/tests. */
    public static String fileTypeSqlCondition(String fileType) {
        return fileType == null ? "TRUE" : fileTypesSqlCondition(List.of(fileType), false);
    }

    public static boolean isBusinessFollowUpQuestion(String question) {
        String q = AiKnowledgeService.fold(question);
        if (isImplicitBusinessReferenceQuestion(question)) return true;
        boolean refersSet = Pattern.compile("\\b(trong so do|trong danh sach|danh sach tren|danh sach goc|toan bo danh sach|so tren|cac cong ty do|nhung cong ty do|cac dn do|cac dn|dn nao|vua tra|moi tra|cong ty nao|doanh nghiep nao|ma nao)\\b")
                .matcher(q).find();
        boolean hasFilter = Pattern.compile("\\b(ha noi|o hn|tai hn|tp hn|ho chi minh|hcm|tphcm|sai gon|da nang|hai phong|can tho|dia chi|tinh|thanh pho|hoat dong|ngung|tam ngung|loi|that bai|loc|nganh nghe|von|giam doc|nguoi dai dien)\\b")
                .matcher(q).find()
                || LOCATION_CLAUSE.matcher(q).find();
        return refersSet && hasFilter;
    }

    public static boolean isImplicitBusinessReferenceQuestion(String question) {
        return question != null
                && IMPLICIT_BUSINESS_REFERENCE.matcher(AiKnowledgeService.fold(question)).find();
    }
}
