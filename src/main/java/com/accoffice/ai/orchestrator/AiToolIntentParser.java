package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ChatRoute;
import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.ai.orchestrator.OrchestratorContracts.ExportScope;
import com.accoffice.ai.orchestrator.OrchestratorContracts.ToolPlan;
import com.accoffice.ai.orchestrator.OrchestratorContracts.ToolStep;
import com.accoffice.ai.rag.AiKnowledgeService;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Structured intent & multi-step plan parser for Wave 3 (D3.1).
 *
 * Design principles (no noun blacklists):
 * 1. Separate data source classification from dataset scope words ("tất cả", "danh sách gốc", "vừa lọc").
 * 2. Scope words NEVER prove that a numeric sequence is a business MST.
 * 3. Check personal-files domain BEFORE personal-tax so refusal messages always match the exact data type.
 * 4. Allowlist inheritance: only reuse the conversation's previous business MST snapshot when the request
 *    either explicitly names business MST/companies OR is a bare export/reference to the previous result
 *    with NO unrecognized dataset phrase left over.
 * 5. Filter extraction works before OR after "xuất", accented OR unaccented, and never drops conditions.
 */
public final class AiToolIntentParser {
    private static final Pattern BUSINESS_CODE = Pattern.compile("(?<![\\p{L}\\d-])(?:\\d{10}(?:-\\d{3})?)(?![\\p{L}\\d-])");
    private static final Pattern BRANCH_CODE = Pattern.compile("(?<![\\p{L}\\d-])\\d{10}-\\d{3}(?![\\p{L}\\d-])");
    private static final Pattern TWELVE_DIGIT_ID = Pattern.compile("(?<![\\p{L}\\d-])\\d{12}(?![\\p{L}\\d-])");

    // Verbs & formats (matched on accent-folded text)
    private static final Pattern EXPORT_VERB = Pattern.compile("\\b(xuat|tai|tao file|ket xuat|export|download|luu ra)\\b");
    private static final Pattern EXCEL_WORD = Pattern.compile("\\b(excel|xlsx|bang tinh|trang tinh|file excel|tep excel)\\b");
    private static final Pattern WORD_FORMAT = Pattern.compile("\\b(word|docx|file word|tep word)\\b");
    private static final Pattern PDF_FORMAT = Pattern.compile("\\b(pdf|file pdf|tep pdf)\\b");

    // Guard / exclusion queries (NOT export workflow commands)
    private static final Pattern NON_WORKFLOW = Pattern.compile(
            "\\b(khong xuat|dung xuat|la gi|nhu the nao|o dau|chuc nang|bao nhieu|may file|may tep|so luong|tong so|dem|thong ke|tai len)\\b"
    );

    // Explicit data-source classifiers (NO scope words here!)
    private static final Pattern PERSONAL_FILES = Pattern.compile(
            "\\b(file|files|tep|tap tin|kho ca nhan|kho rieng|thu muc|thung rac|tep tam|file tam)\\b"
    );
    private static final Pattern PERSONAL_TAX = Pattern.compile(
            "\\b(mst ca nhan|ma so thue ca nhan|ma thue ca nhan|ca nhan|tncn|cccd|can cuoc|cmnd)\\b"
    );
    private static final Pattern NON_TAX_IDENTIFIER = Pattern.compile(
            "\\b(dien thoai|sdt|so dien thoai|so tai khoan|stk|tai khoan ngan hang|ma don hang|so hoa don|bien so|so bao hiem|bhyt)\\b"
    );
    private static final String BUSINESS_NOUN =
            "(?:mst|ma so thue|ma thue|ma so doanh nghiep|ma so dn|cong ty|doanh nghiep|cty|dn)";
    private static final Pattern BUSINESS_DOMAIN = Pattern.compile("\\b" + BUSINESS_NOUN + "\\b");
    private static final Pattern BUSINESS_COUNT = Pattern.compile("\\b([0-9]{1,9})\\s+(?=" + BUSINESS_NOUN + "\\b)");
    private static final Pattern LOOKUP_VERB = Pattern.compile("\\b(tra|tra cuu|tim|kiem tra|check)\\b");

    // Scope markers (ONLY control input dataset scope, NEVER data-source type!)
    private static final Pattern ROOT_SCOPE = Pattern.compile("\\b(danh sach goc|tap goc|toan bo|tat ca|ban dau|tu dau)\\b");
    private static final Pattern FILTERED_SCOPE = Pattern.compile(
            "\\b(vua loc|da loc|ket qua loc|tap da loc|nhom vua loc|trong so do|so do|cac cong ty do|nhung cong ty do|vua tim)\\b"
    );

    // Explicit reference to the conversation's previous lookup result (for allowlist inheritance)
    private static final Pattern EXPLICIT_PRIOR_REFERENCE = Pattern.compile(
            "\\b(danh sach goc|tap goc|vua loc|da loc|ket qua loc|tap da loc|nhom vua loc|trong so do|so do|vua tra|moi tra|da tra|vua tim|ket qua tren|du lieu tren|danh sach tren|bang tren)\\b"
    );

    // Filter intent cues: if ANY of these appear and filter parsing returns null, CLARIFY instead of exporting broader data
    private static final Pattern FILTER_INTENT_CUE = Pattern.compile(
            "\\b(loc|chi lay|chi xuat|nhung cong ty|cac cong ty o|cong ty o|cong ty tai|dn o|dn tai|o |tai |khong o|khong tai|khong phai|tru |ngoai tru|loai tru|dang hoat dong|ngung hoat dong|tam ngung|ma loi|bi loi|loi tra cuu|tinh |thanh pho |nganh|linh vuc|von|doanh thu|giam doc|nguoi dai dien|thanh lap|quy mo|lon hon|nho hon)\\b"
    );

    // Accent-folded export command clause patterns
    private static final Pattern TRAILING_EXPORT_PHRASE = Pattern.compile(
            "(?:,|;|\\s|\\b(?:roi|sau do|tiep theo|va|de)\\b)*\\b(?:xuat|tai|tao file|ket xuat|export|download|luu ra)\\b(?:\\s+(?:ra|sang|thanh|vao|ve|file|tep|bang tinh|trang tinh|excel|xlsx|word|docx|pdf|cho toi|giup toi|cho minh|giup minh|voi|nhe|a|di|ngay|luon))*\\s*$"
    );
    private static final Pattern LEADING_EXPORT_VERB = Pattern.compile(
            "^\\s*\\b(?:hay|vui long|giup toi|giup minh)?\\s*(?:xuat|tai|tao file|ket xuat|export|download|luu ra)\\b(?:\\s+(?:file|tep))?(?:\\s+(?:excel|xlsx|bang tinh|trang tinh|word|docx|pdf))?\\s*(?:ra|sang|ve|cho)?\\s*"
    );
    private static final Pattern INLINE_FORMAT_TAIL = Pattern.compile(
            "\\s*(?:ra|sang|thanh|vao|ve)?\\s*\\b(?:file|tep)?\\s*\\b(?:excel|xlsx|bang tinh|trang tinh|word|docx|pdf)\\b(?:\\s+(?:cho toi|giup toi|cho minh|giup minh|voi|nhe|a|di))*\\s*$"
    );
    private static final Pattern SPLIT_CONNECTORS = Pattern.compile(
            "\\s*(?:,|;|\\n+|\\b(?:roi|sau do|tiep theo)\\b)\\s*"
    );

    // Filter syntax connector words (stripped only when paired with a parsed BusinessFilter)
    private static final Pattern ALLOWED_FILTER_SYNTAX = Pattern.compile(
            "\\b(?:loc|chi lay|chi xuat|chi|lay|o|tai(?!\\s+khoan\\b)|dia chi|thuoc|tinh|thanh pho|tp|khong o|khong tai|khong phai|khong thuoc|khong con|khong|tru|ngoai tru|loai tru|loai bo|bo qua|hoac|hay|nhung|ma|con|dang hoat dong|con hoat dong|hoat dong binh thuong|ngung hoat dong|tam ngung|da dong|nghi|giai the|trang thai|bi loi|loi tra cuu|khong tra duoc|khong tim thay|that bai|ma loi|loi|hn|hcm|tphcm|sai gon)\\b"
    );
    private static final Pattern ALLOWED_STANDALONE_TOKENS = Pattern.compile(
            "\\b(?:danh sach goc|tap goc|ket qua loc|tap da loc|nhom vua loc|trong so do|so do|vua loc|da loc|vua tra|moi tra|da tra|vua tim|ket qua tren|du lieu tren|danh sach tren|bang tren|danh sach|tap|ket qua|du lieu|bang|toan bo|tat ca|ban dau|tu dau|ma so doanh nghiep|ma so thue|ma so dn|ma thue|doanh nghiep|cong ty|cty|dn|mst|cac|nhung|cua|tu|lai|nay|tren|do|cho|toi|minh|em|giup|voi|nhe|a|di|ngay|luon|hay|vui long|file|tep|excel|xlsx|bang tinh|trang tinh|ra|sang|thanh|vao|ve|xuat|tai|tao file|ket xuat|export|download|luu ra|roi|sau do|tiep theo|va|tra cuu|tra|tim|kiem tra|check|so)\\b"
    );

    public enum DataSource {
        BUSINESS_MST,
        PERSONAL_FILES,
        PERSONAL_TAX,
        NON_TAX_IDENTIFIER,
        UNSPECIFIED
    }

    private AiToolIntentParser() {}

    /**
     * Classify ONLY from explicit domain/identifier evidence.
     * Scope words ("tất cả", "toàn bộ", "danh sách gốc", "vừa lọc") NEVER determine DataSource.
     */
    public static DataSource classifyDataSource(String folded, String rawText) {
        // Check PERSONAL_FILES before PERSONAL_TAX so "file cá nhân" never reports an MST cá nhân error.
        if (PERSONAL_FILES.matcher(folded).find() && !onlyFormatWordFile(folded)) {
            return DataSource.PERSONAL_FILES;
        }
        if (PERSONAL_TAX.matcher(folded).find() || TWELVE_DIGIT_ID.matcher(rawText).find()) {
            return DataSource.PERSONAL_TAX;
        }
        if (NON_TAX_IDENTIFIER.matcher(folded).find()) {
            return DataSource.NON_TAX_IDENTIFIER;
        }
        if (BUSINESS_DOMAIN.matcher(folded).find() || BRANCH_CODE.matcher(rawText).find()) {
            return DataSource.BUSINESS_MST;
        }
        return DataSource.UNSPECIFIED;
    }

    /** True when "file" / "tệp" only modifies the output format (e.g., "file Excel", "tệp Word", "file PDF"). */
    private static boolean onlyFormatWordFile(String folded) {
        String withoutFormatFiles = folded.replaceAll("\\b(?:file|tep)\\s+(?:excel|xlsx|word|docx|pdf)\\b", " ");
        withoutFormatFiles = withoutFormatFiles.replaceAll("\\b(?:tao|xuat|luu)\\s+(?:file|tep)\\b", " ");
        return !PERSONAL_FILES.matcher(withoutFormatFiles).find();
    }

    public static Optional<ToolPlan> parse(String rawText) {
        if (rawText == null || rawText.isBlank()) return Optional.empty();
        String text = rawText.strip();
        String q = AiKnowledgeService.fold(text);

        if (NON_WORKFLOW.matcher(q).find()) {
            return Optional.empty();
        }

        boolean mentionsExport = EXPORT_VERB.matcher(q).find();
        boolean mentionsExcel = EXCEL_WORD.matcher(q).find();
        boolean mentionsWord = WORD_FORMAT.matcher(q).find();
        boolean mentionsPdf = PDF_FORMAT.matcher(q).find();

        if (!mentionsExport || (!mentionsExcel && !mentionsWord && !mentionsPdf)) {
            return Optional.empty();
        }

        // "kết quả vừa lọc" refers to a snapshot, never to a new filter expression.
        if (q.matches("xuat (ket qua|danh sach|cac cong ty)( vua loc| vua tra| tren)?( ra)? (excel|xlsx)")) {
            return Optional.of(new ToolPlan(List.of(ToolStep.prepareExport("XLSX", detectScope(q), text)),
                    "Xuất kết quả đã tra"));
        }

        // Priority 1: Explicit unsupported/personal data source protection (accurate message per type!)
        DataSource dataSource = classifyDataSource(q, text);
        if (dataSource == DataSource.PERSONAL_FILES) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "Hiện hệ thống **chưa hỗ trợ xuất Excel danh sách tệp cá nhân**. Hệ thống không dùng lại danh sách MST doanh nghiệp cũ để thay thế.",
                            text
                    )),
                    "Từ chối nguồn tệp cá nhân"
            ));
        }
        if (dataSource == DataSource.PERSONAL_TAX) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "Hiện hệ thống **chưa hỗ trợ tra cứu hàng loạt hoặc xuất Excel cho MST cá nhân / CCCD**. Dữ liệu cá nhân **không được gửi sang VietQR** và hệ thống không dùng lại danh sách doanh nghiệp cũ.",
                            text
                    )),
                    "Từ chối nguồn MST cá nhân/CCCD"
            ));
        }
        if (dataSource == DataSource.NON_TAX_IDENTIFIER) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "AccOffice **không hỗ trợ tra cứu hoặc xuất file cho số điện thoại, số tài khoản, mã đơn hàng hoặc số hóa đơn**. Dữ liệu này không được gửi sang VietQR.",
                            text
                    )),
                    "Từ chối định danh ngoài MST doanh nghiệp"
            ));
        }

        // Format check (Excel supported; Word/PDF reported cleanly)
        String unsupportedFormat = mentionsWord ? "DOCX" : (mentionsPdf ? "PDF" : null);
        if (!mentionsExcel && unsupportedFormat != null) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedExport(unsupportedFormat, text)),
                    "Chưa hỗ trợ xuất " + unsupportedFormat
            ));
        }

        // Scope is parsed INDEPENDENTLY of DataSource
        ExportScope requestedScope = detectScope(q);
        List<String> codes = BUSINESS_CODE.matcher(text).results()
                .map(MatchResult::group)
                .distinct()
                .toList();

        // Unified target-source & filter extraction executed BEFORE ALL branches (with OR without MST codes!).
        String textWithoutCodes = BUSINESS_CODE.matcher(text).replaceAll(" ");
        String foldedWithoutCodes = codes.isEmpty() ? q : AiKnowledgeService.fold(textWithoutCodes);
        // Only a quantity attached to a business noun can be omitted from target validation.
        // Never treat an unrelated number as a quantity or reuse old results for missing codes.
        var counts = BUSINESS_COUNT.matcher(foldedWithoutCodes);
        String targetText = counts.replaceAll("");
        String preCheckFilter = extractFilterCandidateForExistingSet(textWithoutCodes);
        ConversationFilterTool.BusinessFilter preCheckParsed = preCheckFilter != null
                ? ConversationFilterTool.parseBusinessFilter(preCheckFilter)
                : null;

        // First, if the message contains numeric codes without BUSINESS_MST evidence, clarify identifier type.
        if (!codes.isEmpty() && dataSource != DataSource.BUSINESS_MST) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.clarify(
                            "Chưa rõ dãy số bạn cung cấp là **MST doanh nghiệp** hay loại mã khác (ví dụ số điện thoại, MST cá nhân). Vui lòng ghi rõ *“Tra MST doanh nghiệp ...”* trước khi tra cứu và xuất Excel.",
                            text
                    )),
                    "Làm rõ loại mã"
            ));
        }

        // Single unified source/target validation gate for EVERY branch (including requests with MST codes!).
        // Never skips validation just because a business MST appears in the message.
        String unrecognizedTarget = extractUnrecognizedExportTarget(targetText, preCheckParsed);
        if (!unrecognizedTarget.isBlank()) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "Hiện hệ thống chỉ hỗ trợ xuất Excel cho **danh sách doanh nghiệp (MST) đã tra cứu** trong cuộc trò chuyện này. Yêu cầu xuất **“"
                                    + unrecognizedTarget + "”** chưa được hỗ trợ hoặc chưa rõ nguồn dữ liệu, nên hệ thống không gọi tra cứu, không tạo bản xem trước và không thay đổi dữ liệu hội thoại.",
                            text
                    )),
                    "Nguồn dữ liệu chưa hỗ trợ hoặc chưa rõ"
            ));
        }

        // Case 1: Message contains validated business MST codes (source gate already passed!).
        if (counts.reset().find()) {
            int declared = Integer.parseInt(counts.group(1));
            String clarification = null;
            if (counts.find()) {
                clarification = "Bạn vui lòng ghi một số lượng chung cho danh sách MST cần tra.";
            } else if (declared < 1 || declared > ChatRoute.MAX_BUSINESS_CODES) {
                clarification = "Mỗi lần tra từ 1 đến " + ChatRoute.MAX_BUSINESS_CODES
                        + " MST doanh nghiệp khác nhau. Bạn vui lòng kiểm tra lại số lượng hoặc chia nhóm.";
            } else if (declared != codes.size()) {
                clarification = "Bạn yêu cầu tra " + declared + " MST nhưng mình nhận được " + codes.size()
                        + " mã sau khi bỏ trùng. Vui lòng gửi lại danh sách hoặc sửa số lượng trước khi xuất Excel.";
            }
            if (clarification != null) {
                return Optional.of(new ToolPlan(List.of(ToolStep.clarify(clarification, text)), "Làm rõ số lượng MST"));
            }
        }

        if (!codes.isEmpty()) {
            if (codes.size() > ChatRoute.MAX_BUSINESS_CODES) {
                return Optional.of(new ToolPlan(
                        List.of(ToolStep.lookupBusiness(codes, text)),
                        "Vượt giới hạn MST"
                ));
            }
            List<ToolStep> steps = new ArrayList<>();
            steps.add(ToolStep.lookupBusiness(codes, text));

            if (preCheckParsed != null) {
                steps.add(ToolStep.filterBusiness(preCheckFilter, ExportScope.ROOT, preCheckFilter));
                steps.add(ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text));
                return Optional.of(new ToolPlan(steps, "Tra cứu → Lọc → Xuất Excel"));
            }

            if (hasResidualFilterCue(textWithoutCodes)) {
                return Optional.of(new ToolPlan(
                        List.of(ToolStep.clarify(
                                "Mình chưa xác định rõ điều kiện lọc trong yêu cầu của bạn. Vui lòng ghi rõ điều kiện lọc (ví dụ: *“lọc công ty ở Hà Nội”*, *“đang hoạt động”*, *“mã lỗi”*) để tránh xuất sai phạm vi.",
                                text
                        )),
                        "Làm rõ điều kiện lọc"
                ));
            }
            steps.add(ToolStep.prepareExport("XLSX", ExportScope.ROOT, text));
            return Optional.of(new ToolPlan(steps, "Tra cứu → Xuất Excel"));
        }

        // Case 2: Filter + export over existing conversation business MST snapshot.
        // Source gate already passed, so ANY recognized filter condition MUST execute (never silently export all!).
        if (preCheckParsed != null) {
            return Optional.of(new ToolPlan(
                    List.of(
                            ToolStep.filterBusiness(preCheckFilter, requestedScope, preCheckFilter),
                            ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text)
                    ),
                    "Lọc → Xuất Excel"
            ));
        }

        // Safety invariant: NEVER silently drop a filter cue and export a wider dataset.
        if (hasResidualFilterCue(text)) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.clarify(
                            "Mình chưa hiểu rõ điều kiện lọc trong yêu cầu xuất Excel của bạn. Để tránh xuất sai hoặc rộng hơn phạm vi mong muốn, vui lòng nêu rõ tiêu chí (ví dụ: *“ở Hà Nội”*, *“đang hoạt động”*, *“mã lỗi”*) hoặc nói rõ *“xuất danh sách gốc”* / *“xuất các công ty vừa lọc”*.",
                            text
                    )),
                    "Làm rõ điều kiện lọc"
            ));
        }

        // Case 3: Pure standalone export (target allowlist + no filter condition verified above).
        return Optional.of(new ToolPlan(
                List.of(ToolStep.prepareExport("XLSX", requestedScope, text)),
                "Xuất Excel"
        ));
    }

    public static ExportScope detectScope(String folded) {
        if (ROOT_SCOPE.matcher(folded).find()) return ExportScope.ROOT;
        if (FILTERED_SCOPE.matcher(folded).find()) return ExportScope.FILTERED;
        return ExportScope.AUTO;
    }

    /**
     * Returns any unrecognized noun phrase left over after stripping:
     * 1. Allowed export verbs, format words, polite fillers, explicit prior-result references, and business MST terms.
     * 2. When a BusinessFilter was parsed, the actual parsed location keys / status keys / filter syntax connectors.
     *
     * Examples:
     * - "xuat danh sach nhan vien cua cac cong ty o ha noi ra excel" -> "nhan vien" (BLOCKED before filtering!)
     * - "xuat danh sach hoa don cua cac cong ty o ha noi ra excel" -> "hoa don" (BLOCKED before filtering!)
     * - "xuat danh sach khach hang cua cac doanh nghiep o ha noi ra excel" -> "khach hang" (BLOCKED before filtering!)
     * - "xuat cac cong ty o ha noi ra excel" -> "" (ALLOWED!)
     * - "tu danh sach goc, loc cong ty o ha noi roi xuat excel" -> "" (ALLOWED!)
     * - "trong so do chi lay cong ty dang hoat dong roi xuat excel" -> "" (ALLOWED!)
     */
    private static String extractUnrecognizedExportTarget(String folded, ConversationFilterTool.BusinessFilter parsedFilter) {
        String s = folded;
        if (parsedFilter != null) {
            for (String key : parsedFilter.includeAddressKeys()) {
                if (key != null && !key.isBlank()) {
                    s = s.replaceAll("\\b" + Pattern.quote(AiKnowledgeService.fold(key)) + "\\b", " ");
                }
            }
            for (String key : parsedFilter.excludeAddressKeys()) {
                if (key != null && !key.isBlank()) {
                    s = s.replaceAll("\\b" + Pattern.quote(AiKnowledgeService.fold(key)) + "\\b", " ");
                }
            }
            s = ALLOWED_FILTER_SYNTAX.matcher(s).replaceAll(" ");
        }
        s = ALLOWED_STANDALONE_TOKENS.matcher(s).replaceAll(" ");
        s = s.replaceAll("[,;:.!?()\\[\\]\"']+", " ").replaceAll("\\s+", " ").strip();
        return s;
    }

    private static String extractFilterCandidateForExistingSet(String rawText) {
        String strippedRaw = stripExportClausesPreservingDiacritics(rawText);
        if (strippedRaw == null || strippedRaw.isBlank()) {
            return null;
        }
        if (ConversationFilterTool.parseBusinessFilter(strippedRaw) != null) {
            return strippedRaw;
        }
        String foldedStripped = stripExportClausesFolded(AiKnowledgeService.fold(rawText));
        if (foldedStripped != null && !foldedStripped.isBlank()
                && ConversationFilterTool.parseBusinessFilter(foldedStripped) != null) {
            return foldedStripped;
        }
        return null;
    }

    private static String stripExportClausesPreservingDiacritics(String rawText) {
        String s = rawText.strip();
        s = s.replaceAll("(?iu)(?:,|;|\\s+|\\b(?:rồi|roi|sau đó|sau do|tiếp theo|tiep theo|và|va|để|de)\\b)*\\b(?:xuất|xuat|tải|tai|tạo file|tao file|kết xuất|ket xuat|export|download|lưu ra|luu ra)\\b(?:\\s+(?:ra|sang|thành|thanh|vào|vao|về|ve|file|tệp|tep|bảng tính|bang tinh|trang tính|trang tinh|excel|xlsx|word|docx|pdf|cho tôi|cho toi|giúp tôi|giup toi|cho mình|cho minh|giúp mình|giup minh|với|voi|nhé|nhe|ạ|a|đi|di|ngay|luôn|luon))*\\s*$", "").strip();
        s = s.replaceAll("(?iu)^\\s*(?:(?:hãy|hay|vui lòng|vui long|giúp tôi|giup toi|giúp mình|giup minh)\\s+)?\\b(?:xuất|xuat|tải|tai|tạo file|tao file|kết xuất|ket xuat|export|download|lưu ra|luu ra)\\b(?:\\s+(?:file|tệp|tep))?(?:\\s+(?:excel|xlsx|bảng tính|bang tinh|trang tính|trang tinh|word|docx|pdf))?\\s*(?:ra|sang|về|ve|cho)?\\s*", "").strip();
        s = s.replaceAll("(?iu)\\s*(?:ra|sang|thành|thanh|vào|vao|về|ve)?\\s*(?:file|tệp|tep)?\\s*\\b(?:excel|xlsx|bảng tính|bang tinh|trang tính|trang tinh|word|docx|pdf)\\b(?:\\s+(?:cho tôi|cho toi|giúp tôi|giup toi|cho mình|cho minh|giúp mình|giup minh|với|voi|nhé|nhe|ạ|a|đi|di))*\\s*$", "").strip();
        return s;
    }

    private static String stripExportClausesFolded(String foldedText) {
        String s = foldedText.strip();
        s = TRAILING_EXPORT_PHRASE.matcher(s).replaceFirst("").strip();
        s = LEADING_EXPORT_VERB.matcher(s).replaceFirst("").strip();
        s = INLINE_FORMAT_TAIL.matcher(s).replaceFirst("").strip();
        return s;
    }

    private static boolean hasResidualFilterCue(String rawText) {
        String stripped = stripExportClausesFolded(AiKnowledgeService.fold(rawText));
        if (stripped.isBlank()) return false;
        String withoutScope = ROOT_SCOPE.matcher(stripped).replaceAll(" ");
        withoutScope = FILTERED_SCOPE.matcher(withoutScope).replaceAll(" ");
        withoutScope = withoutScope.replaceAll("\\b(cac|nhung|cong ty|doanh nghiep|cty|dn|mst|ma so thue|tu|cho toi|giup toi|nay|tren)\\b", " ").strip();
        if (withoutScope.isBlank()) return false;
        return FILTER_INTENT_CUE.matcher(" " + stripped + " ").find();
    }
}
