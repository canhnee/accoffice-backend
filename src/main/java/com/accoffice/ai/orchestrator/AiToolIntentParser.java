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
 * Deterministic intent & multi-step plan parser for Wave 3 (D3.1).
 * Supports both:
 * 1. Single-turn standalone export ("Xuất Excel cho tôi", "Xuất danh sách gốc ra Excel", "Xuất các công ty vừa lọc ra Excel")
 * 2. Multi-step chained requests ("Tra 10 MST này, lọc công ty ở Hà Nội rồi xuất Excel")
 * Also gracefully detects unsupported Word/PDF export requests.
 */
public final class AiToolIntentParser {
    private static final Pattern CODE = Pattern.compile("(?<![\\p{L}\\d-])(?:\\d{10}(?:-\\d{3})?)(?![\\p{L}\\d-])");
    private static final Pattern EXPORT_VERB = Pattern.compile("\\b(xuat|tai|tao file|ket xuat|export|download|luu ra)\\b");
    private static final Pattern EXCEL_WORD = Pattern.compile("\\b(excel|xlsx|bang tinh|trang tinh|file excel|tep excel)\\b");
    private static final Pattern WORD_FORMAT = Pattern.compile("\\b(word|docx|file word|tep word)\\b");
    private static final Pattern PDF_FORMAT = Pattern.compile("\\b(pdf|file pdf|tep pdf)\\b");
    private static final Pattern TAX_WORD = Pattern.compile("\\b(mst|ma so thue|ma thue|ma so doanh nghiep|ma so dn|cong ty|doanh nghiep|cty|dn)\\b");
    private static final Pattern LOOKUP_VERB = Pattern.compile("\\b(tra|tra cuu|tim|kiem tra|check)\\b");
    private static final Pattern ROOT_SCOPE = Pattern.compile("\\b(danh sach goc|toan bo|tat ca|tap goc|ban dau|tu dau)\\b");
    private static final Pattern FILTERED_SCOPE = Pattern.compile("\\b(vua loc|da loc|ket qua loc|tap da loc|nhom vua loc|so do|cac cong ty do|nhung cong ty do|vua tim)\\b");
    private static final Pattern FILTER_CUE = Pattern.compile("\\b(loc|chi lay|o |tai |ha noi|ho chi minh|hcm|da nang|hai phong|can tho|bac ninh|dang hoat dong|ngung hoat dong|tam ngung|ma loi|bi loi|loi tra cuu)\\b");
    private static final Pattern SPLIT_CONNECTORS = Pattern.compile("\\s*(?:\\broi\\b|\\bsau do\\b|\\btiep theo\\b|\\bva xuat\\b|\\bxuat\\b|;|\\n+)\\s*");

    private AiToolIntentParser() {}

    public static Optional<ToolPlan> parse(String rawText) {
        if (rawText == null || rawText.isBlank()) return Optional.empty();
        String text = rawText.strip();
        String q = AiKnowledgeService.fold(text);

        // Ignore negative/explanatory questions and personal-file counting queries (e.g., "đã tải lên bao nhiêu file PDF?")
        if (q.matches(".*\\b(khong xuat|dung xuat|la gi|nhu the nao|o dau|chuc nang|bao nhieu|may file|may tep|so luong|tong so|dem|thong ke|tai len)\\b.*")) {
            return Optional.empty();
        }

        boolean mentionsExport = EXPORT_VERB.matcher(q).find();
        boolean mentionsExcel = EXCEL_WORD.matcher(q).find();
        boolean mentionsWord = WORD_FORMAT.matcher(q).find();
        boolean mentionsPdf = PDF_FORMAT.matcher(q).find();

        if (!mentionsExport || (!mentionsExcel && !mentionsWord && !mentionsPdf)) {
            return Optional.empty();
        }

        String unsupportedFormat = mentionsWord ? "DOCX" : (mentionsPdf ? "PDF" : null);
        if (!mentionsExcel && unsupportedFormat != null) {
            return Optional.of(new ToolPlan(
                    List.of(ToolStep.unsupportedExport(unsupportedFormat, text)),
                    "Chưa hỗ trợ xuất " + unsupportedFormat
            ));
        }

        ExportScope requestedScope = detectScope(q);
        List<String> codes = CODE.matcher(text).results()
                .map(MatchResult::group)
                .distinct()
                .toList();

        List<ToolStep> steps = new ArrayList<>();

        // Case 1: Message includes business MST codes (chained lookup -> optional filter -> export)
        if (!codes.isEmpty() && (TAX_WORD.matcher(q).find() || LOOKUP_VERB.matcher(q).find())) {
            if (codes.size() > ChatRoute.MAX_BUSINESS_CODES) {
                // Let the orchestrator halt cleanly with the standard max-code limit message
                steps.add(ToolStep.lookupBusiness(codes, text));
                return Optional.of(new ToolPlan(steps, "Vượt giới hạn MST"));
            }
            steps.add(ToolStep.lookupBusiness(codes, text));

            String filterCandidate = extractFilterSegment(text, codes);
            boolean hasExplicitFilter = filterCandidate != null && !filterCandidate.isBlank()
                    && (FILTER_CUE.matcher(AiKnowledgeService.fold(filterCandidate)).find())
                    && ConversationFilterTool.parseBusinessFilter(filterCandidate) != null;

            if (hasExplicitFilter) {
                steps.add(ToolStep.filterBusiness(filterCandidate, ExportScope.ROOT, filterCandidate));
                steps.add(ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text));
            } else {
                steps.add(ToolStep.prepareExport("XLSX", ExportScope.ROOT, text));
            }
            return Optional.of(new ToolPlan(steps, hasExplicitFilter ? "Tra cứu → Lọc → Xuất Excel" : "Tra cứu → Xuất Excel"));
        }

        // Case 2: Follow-up filter + export in one message (no new MST codes)
        String filterWithoutExport = stripExportClause(text);
        if (filterWithoutExport != null && !filterWithoutExport.isBlank()
                && !ROOT_SCOPE.matcher(AiKnowledgeService.fold(filterWithoutExport)).find()
                && ConversationFilterTool.parseBusinessFilter(filterWithoutExport) != null
                && !FILTERED_SCOPE.matcher(AiKnowledgeService.fold(filterWithoutExport)).find()) {
            steps.add(ToolStep.filterBusiness(filterWithoutExport, requestedScope, filterWithoutExport));
            steps.add(ToolStep.prepareExport("XLSX", ExportScope.FILTERED, text));
            return Optional.of(new ToolPlan(steps, "Lọc → Xuất Excel"));
        }

        // Case 3: Standalone export of current/root/filtered conversation dataset
        steps.add(ToolStep.prepareExport("XLSX", requestedScope, text));
        return Optional.of(new ToolPlan(steps, "Xuất Excel"));
    }

    public static ExportScope detectScope(String folded) {
        if (ROOT_SCOPE.matcher(folded).find()) return ExportScope.ROOT;
        if (FILTERED_SCOPE.matcher(folded).find()) return ExportScope.FILTERED;
        return ExportScope.AUTO;
    }

    private static String extractFilterSegment(String rawText, List<String> codes) {
        String withoutCodes = rawText;
        for (String c : codes) {
            withoutCodes = withoutCodes.replace(c, " ");
        }
        String[] parts = SPLIT_CONNECTORS.split(withoutCodes);
        for (String part : parts) {
            String trimmed = part.strip();
            if (trimmed.isBlank()) continue;
            String f = AiKnowledgeService.fold(trimmed);
            if (EXCEL_WORD.matcher(f).find() && EXPORT_VERB.matcher(f).find()) continue;
            if (FILTER_CUE.matcher(f).find() && ConversationFilterTool.parseBusinessFilter(trimmed) != null) {
                return trimmed;
            }
        }
        // Fallback: check the substring before "xuat" / "roi xuat"
        String beforeExport = stripExportClause(withoutCodes);
        if (beforeExport != null && !beforeExport.isBlank()
                && ConversationFilterTool.parseBusinessFilter(beforeExport) != null) {
            return beforeExport;
        }
        return null;
    }

    private static String stripExportClause(String rawText) {
        // Remove trailing export clause like ", roi xuat excel cho toi" / "ra excel"
        String cleaned = rawText.replaceAll("(?iu)(?:,|;|\\b(?:rồi|sau đó|và|để)\\b)?\\s*\\b(?:xuất|tải|tạo file|kết xuất|export|download|lưu ra)\\b.*$", "").strip();
        if (cleaned.equals(rawText.strip())) return null;
        return cleaned;
    }
}
