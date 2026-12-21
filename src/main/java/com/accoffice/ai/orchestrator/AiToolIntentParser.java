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
 * Separates four concerns explicitly before building any execution plan:
 * 1. Data source & identifier protection (NEVER routes personal MST/CCCD/phone/bank/files to VietQR or old MST snapshots)
 * 2. Export format detection (XLSX supported; DOCX/PDF reported cleanly)
 * 3. Input dataset scope (ROOT vs FILTERED vs AUTO)
 * 4. Filter condition extraction (works before OR after "xuất", accented OR unaccented Vietnamese, never drops conditions)
 */
public final class AiToolIntentParser {
    private static final Pattern BUSINESS_CODE = Pattern.compile("(?<![\\p{L}\\d-])(?:\\d{10}(?:-\\d{3})?)(?![\\p{L}\\d-])");
    private static final Pattern TWELVE_DIGIT_ID = Pattern.compile("(?<![\\p{L}\\d-])\\d{12}(?![\\p{L}\\d-])");

    // Verbs & formats (matched on accent-folded text!)
    private static final Pattern EXPORT_VERB = Pattern.compile("\\b(xuat|tai|tao file|ket xuat|export|download|luu ra)\\b");
    private static final Pattern EXCEL_WORD = Pattern.compile("\\b(excel|xlsx|bang tinh|trang tinh|file excel|tep excel)\\b");
    private static final Pattern WORD_FORMAT = Pattern.compile("\\b(word|docx|file word|tep word)\\b");
    private static final Pattern PDF_FORMAT = Pattern.compile("\\b(pdf|file pdf|tep pdf)\\b");

    // Guard / exclusion queries (NOT export workflow commands)
    private static final Pattern NON_WORKFLOW = Pattern.compile(
            "\\b(khong xuat|dung xuat|la gi|nhu the nao|o dau|chuc nang|bao nhieu|may file|may tep|so luong|tong so|dem|thong ke|tai len)\\b"
    );

    // Data source classifiers (checked BEFORE any business MST or export fallback!)
    private static final Pattern PERSONAL_TAX = Pattern.compile(
            "\\b(mst ca nhan|ma so thue ca nhan|ma thue ca nhan|ca nhan|tncn|cccd|can cuoc|cmnd)\\b"
    );
    private static final Pattern NON_TAX_IDENTIFIER = Pattern.compile(
            "\\b(dien thoai|sdt|so dien thoai|so tai khoan|stk|tai khoan ngan hang|ma don hang|so hoa don|bien so|so bao hiem|bhyt)\\b"
    );
    private static final Pattern PERSONAL_FILES = Pattern.compile(
            "\\b(file ca nhan|cac file|danh sach file|danh sach tep|tep ca nhan|tep cua toi|file cua toi|kho ca nhan|kho rieng|thu muc|thung rac|tep tam|file tam)\\b"
    );
    private static final Pattern OTHER_UNSUPPORTED_DOMAIN = Pattern.compile(
            "\\b(bhxh|bao hiem xa hoi|hoa don da phat hanh|tk01|album|bai viet|huong dan|nhat ky|nguoi dung|tai khoan)\\b"
    );
    private static final Pattern BUSINESS_DOMAIN = Pattern.compile(
            "\\b(mst|ma so thue|ma thue|ma so doanh nghiep|ma so dn|cong ty|doanh nghiep|cty|dn)\\b"
    );
    private static final Pattern LOOKUP_VERB = Pattern.compile("\\b(tra|tra cuu|tim|kiem tra|check)\\b");

    // Scope markers
    private static final Pattern ROOT_SCOPE = Pattern.compile("\\b(danh sach goc|tap goc|toan bo|tat ca|ban dau|tu dau)\\b");
    private static final Pattern FILTERED_SCOPE = Pattern.compile(
            "\\b(vua loc|da loc|ket qua loc|tap da loc|nhom vua loc|trong so do|so do|cac cong ty do|nhung cong ty do|vua tim)\\b"
    );

    // Filter intent cues: if ANY of these appear and filter parsing returns null, CLARIFY instead of exporting broader data!
    private static final Pattern FILTER_INTENT_CUE = Pattern.compile(
            "\\b(loc|chi lay|chi xuat|nhung cong ty|cac cong ty o|cong ty o|cong ty tai|dn o|dn tai|o |tai |khong o|khong tai|khong phai|tru |ngoai tru|loai tru|dang hoat dong|ngung hoat dong|tam ngung|ma loi|bi loi|loi tra cuu|tinh |thanh pho |nganh|linh vuc|von|doanh thu|giam doc|nguoi dai dien|thanh lap|quy mo|lon hon|nho hon)\\b"
    );

    // Accent-folded export command clause patterns (stripped while preserving the filter criteria)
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

    public enum DataSource {
        BUSINESS_MST,
        PERSONAL_TAX,
        NON_TAX_IDENTIFIER,
        PERSONAL_FILES,
        OTHER_UNSUPPORTED_DOMAIN,
        UNSPECIFIED
    }

    private AiToolIntentParser() {}

    public static DataSource classifyDataSource(String folded, String rawText) {
        if (PERSONAL_TAX.matcher(folded).find() || TWELVE_DIGIT_ID.matcher(rawText).find()) {
            return DataSource.PERSONAL_TAX;
        }
        if (NON_TAX_IDENTIFIER.matcher(folded).find()) {
            return DataSource.NON_TAX_IDENTIFIER;
        }
        if (PERSONAL_FILES.matcher(folded).find()) {
            return DataSource.PERSONAL_FILES;
        }
        if (OTHER_UNSUPPORTED_DOMAIN.matcher(folded).find() && !BUSINESS_DOMAIN.matcher(folded).find()) {
            return DataSource.OTHER_UNSUPPORTED_DOMAIN;
        }
        if (BUSINESS_DOMAIN.matcher(folded).find()
                || ROOT_SCOPE.matcher(folded).find()
                || FILTERED_SCOPE.matcher(folded).find()) {
            return DataSource.BUSINESS_MST;
        }
        return DataSource.UNSPECIFIED;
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

        // Priority 1: Protect data source & identifiers BEFORE planning any lookup or export!
        DataSource dataSource = classifyDataSource(q, text);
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
        if (dataSource == DataSource.PERSONAL_FILES) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "Hiện hệ thống **chưa hỗ trợ xuất Excel danh sách tệp cá nhân**. Hệ thống không dùng lại danh sách MST doanh nghiệp cũ để thay thế.",
                            text
                    )),
                    "Từ chối nguồn tệp cá nhân"
            ));
        }
        if (dataSource == DataSource.OTHER_UNSUPPORTED_DOMAIN) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedDataSource(
                            "Nguồn dữ liệu bạn yêu cầu hiện **chưa hỗ trợ xuất Excel trực tiếp từ trợ lý**. Hệ thống không dùng lại danh sách MST doanh nghiệp cũ để thay thế.",
                            text
                    )),
                    "Nguồn chưa hỗ trợ xuất file"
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

        ExportScope requestedScope = detectScope(q);
        List<String> codes = BUSINESS_CODE.matcher(text).results()
                .map(MatchResult::group)
                .distinct()
                .toList();

        // Case 1: Chained lookup (only allowed when codes are valid business MSTs!)
        if (!codes.isEmpty() && (dataSource == DataSource.BUSINESS_MST || LOOKUP_VERB.matcher(q).find())) {
            if (dataSource != DataSource.BUSINESS_MST) {
                return Optional.of(new ToolPlan(
                        List.of(ToolStep.clarify(
                                "Chưa rõ dãy số bạn cung cấp là **MST doanh nghiệp** hay loại mã khác. Vui lòng ghi rõ *“Tra MST doanh nghiệp ...”* trước khi xuất Excel.",
                                text
                        )),
                        "Làm rõ loại mã"
                ));
            }
            if (codes.size() > ChatRoute.MAX_BUSINESS_CODES) {
                return Optional.of(new ToolPlan(
                        List.of(ToolStep.lookupBusiness(codes, text)),
                        "Vượt giới hạn MST"
                ));
            }
            List<ToolStep> steps = new ArrayList<>();
            steps.add(ToolStep.lookupBusiness(codes, text));

            String filterCandidate = extractFilterSegment(text, codes);
            if (filterCandidate != null) {
                steps.add(ToolStep.filterBusiness(filterCandidate, ExportScope.ROOT, filterCandidate));
                steps.add(ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text));
                return Optional.of(new ToolPlan(steps, "Tra cứu → Lọc → Xuất Excel"));
            }

            // If user seemed to state a filter condition that couldn't be parsed, do NOT silently drop it!
            String residual = removeCodes(text, codes);
            if (hasResidualFilterCue(residual)) {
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

        // Case 2: Filter + export (supports ROOT + filter, FILTERED/follow-up + filter, before OR after "xuất", accented OR unaccented!)
        String filterCandidate = extractFilterCandidateForExistingSet(text);
        if (filterCandidate != null) {
            ConversationFilterTool.BusinessFilter parsed = ConversationFilterTool.parseBusinessFilter(filterCandidate);
            if (parsed != null) {
                // Scope of INPUT set for filtering (ROOT if explicitly asked for root; FILTERED if asked "trong số đó"/"vừa lọc"; else AUTO)
                ExportScope inputScope = requestedScope;
                return Optional.of(new ToolPlan(
                        List.of(
                                ToolStep.filterBusiness(filterCandidate, inputScope, filterCandidate),
                                ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text)
                        ),
                        "Lọc → Xuất Excel"
                ));
            }
        }

        // Safety invariant: NEVER silently drop a filter condition and export a wider dataset!
        if (hasResidualFilterCue(text)) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.clarify(
                            "Mình chưa hiểu rõ điều kiện lọc trong yêu cầu xuất Excel của bạn. Để tránh xuất sai hoặc rộng hơn phạm vi mong muốn, vui lòng nêu rõ tiêu chí (ví dụ: *“ở Hà Nội”*, *“đang hoạt động”*, *“mã lỗi”*) hoặc nói rõ *“xuất danh sách gốc”* / *“xuất các công ty vừa lọc”*.",
                            text
                    )),
                    "Làm rõ điều kiện lọc"
            ));
        }

        // Case 3: Pure standalone export ("Xuất Excel", "Xuất danh sách gốc ra Excel", "Xuất các công ty vừa lọc ra Excel")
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

    private static String extractFilterCandidateForExistingSet(String rawText) {
        // Build an accent-folded view for stripping export commands, preserving original Vietnamese text when possible
        String strippedRaw = stripExportClausesPreservingDiacritics(rawText);
        if (strippedRaw == null || strippedRaw.isBlank()) {
            return null;
        }
        if (ConversationFilterTool.parseBusinessFilter(strippedRaw) != null) {
            return strippedRaw;
        }
        // Fallback: folded text (handles unaccented "Loc cong ty o Ha Noi roi xuat Excel")
        String foldedStripped = stripExportClausesFolded(AiKnowledgeService.fold(rawText));
        if (foldedStripped != null && !foldedStripped.isBlank()
                && ConversationFilterTool.parseBusinessFilter(foldedStripped) != null) {
            return foldedStripped;
        }
        return null;
    }

    private static String stripExportClausesPreservingDiacritics(String rawText) {
        String s = rawText.strip();
        // Remove trailing export phrase (accented or unaccented) using case-insensitive patterns
        s = s.replaceAll("(?iu)(?:,|;|\\s+|\\b(?:rồi|roi|sau đó|sau do|tiếp theo|tiep theo|và|va|để|de)\\b)*\\b(?:xuất|xuat|tải|tai|tạo file|tao file|kết xuất|ket xuat|export|download|lưu ra|luu ra)\\b(?:\\s+(?:ra|sang|thành|thanh|vào|vao|về|ve|file|tệp|tep|bảng tính|bang tinh|trang tính|trang tinh|excel|xlsx|word|docx|pdf|cho tôi|cho toi|giúp tôi|giup toi|cho mình|cho minh|giúp mình|giup minh|với|voi|nhé|nhe|ạ|a|đi|di|ngay|luôn|luon))*\\s*$", "").strip();
        // Remove leading export verb for phrases like "Xuất các công ty ở Hà Nội ra Excel" or "Xuất file Excel các công ty ở Hà Nội"
        s = s.replaceAll("(?iu)^\\s*(?:(?:hãy|hay|vui lòng|vui long|giúp tôi|giup toi|giúp mình|giup minh)\\s+)?\\b(?:xuất|xuat|tải|tai|tạo file|tao file|kết xuất|ket xuat|export|download|lưu ra|luu ra)\\b(?:\\s+(?:file|tệp|tep))?(?:\\s+(?:excel|xlsx|bảng tính|bang tinh|trang tính|trang tinh|word|docx|pdf))?\\s*(?:ra|sang|về|ve|cho)?\\s*", "").strip();
        // Remove trailing format tail like "ra Excel cho tôi"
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

    private static String extractFilterSegment(String rawText, List<String> codes) {
        String withoutCodes = removeCodes(rawText, codes);
        String candidate = extractFilterCandidateForExistingSet(withoutCodes);
        if (candidate != null) {
            return candidate;
        }
        String[] parts = SPLIT_CONNECTORS.split(AiKnowledgeService.fold(withoutCodes));
        for (String part : parts) {
            String trimmed = part.strip();
            if (trimmed.isBlank()) continue;
            if (EXCEL_WORD.matcher(trimmed).find() && EXPORT_VERB.matcher(trimmed).find()) continue;
            if (ConversationFilterTool.parseBusinessFilter(trimmed) != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String removeCodes(String rawText, List<String> codes) {
        String out = rawText;
        for (String c : codes) {
            out = out.replace(c, " ");
        }
        return out;
    }

    private static boolean hasResidualFilterCue(String rawText) {
        String stripped = stripExportClausesFolded(AiKnowledgeService.fold(rawText));
        if (stripped.isBlank()) return false;
        // Pure scope phrases ("danh sach goc", "cac cong ty vua loc") are NOT filter conditions
        String withoutScope = ROOT_SCOPE.matcher(stripped).replaceAll(" ");
        withoutScope = FILTERED_SCOPE.matcher(withoutScope).replaceAll(" ");
        withoutScope = withoutScope.replaceAll("\\b(cac|nhung|cong ty|doanh nghiep|cty|dn|mst|ma so thue|tu|cho toi|giup toi|nay|tren)\\b", " ").strip();
        if (withoutScope.isBlank()) return false;
        return FILTER_INTENT_CUE.matcher(" " + stripped + " ").find();
    }
}
