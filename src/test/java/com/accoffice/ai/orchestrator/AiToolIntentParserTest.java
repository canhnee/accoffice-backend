package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.ExportScope;
import com.accoffice.ai.orchestrator.OrchestratorContracts.StepType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class AiToolIntentParserTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
    void declaredCountChecksInputBeforeFiltering(int count) {
        var codes = java.util.stream.IntStream.rangeClosed(1, count)
                .mapToObj(i -> "0" + (100000000 + i)).toList();
        var plan = AiToolIntentParser.parse("Tra " + count
                + " MST này, lọc công ty ở Hà Nội rồi xuất Excel: " + String.join("\n", codes)).orElseThrow();
        assertEquals(codes, plan.steps().get(0).codes());
        assertEquals(java.util.List.of(StepType.LOOKUP_BUSINESS, StepType.FILTER_BUSINESS, StepType.PREPARE_EXPORT),
                plan.steps().stream().map(step -> step.type()).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Tra 2 MST 0100000001 rồi xuất Excel",
            "Tra 1 MST 0100000001 và 0100000002 rồi xuất Excel",
            "Tra 2 MST 0100000001 và 0100000001 rồi xuất Excel",
            "Tra 0 MST rồi xuất Excel",
            "Tra 11 MST rồi xuất Excel",
            "Tra 2 doanh nghiệp rồi xuất Excel",
            "Tra 1 MST và 2 MST 0100000001 rồi xuất Excel"
    })
    void invalidCountNeverStartsLookupOrExport(String input) {
        var steps = AiToolIntentParser.parse(input).orElseThrow().steps();
        assertEquals(1, steps.size());
        assertEquals(StepType.CLARIFY_REQUEST, steps.get(0).type());
    }

    @Test
    void countedSourcePreservesBranchesAndRejectsForeignTargets() {
        var plan = AiToolIntentParser.parse("Tra 2 ma so thue 0100000001, 0100000001-001 roi xuat Excel").orElseThrow();
        assertEquals(java.util.List.of("0100000001", "0100000001-001"), plan.steps().get(0).codes());
        for (String input : java.util.List.of(
                "Tra 1 MST 0100000001 rồi xuất danh sách hóa đơn ra Excel",
                "Tra 1 MST cá nhân 0100000001 rồi xuất Excel",
                "Tra 1 MST 0100000001 rồi xuất Excel 2026")) {
            assertEquals(StepType.UNSUPPORTED_DATA_SOURCE, AiToolIntentParser.parse(input).orElseThrow().steps().get(0).type());
        }
    }


    @Test
    void parsesChainedLookupFilterExport() {
        var plan = AiToolIntentParser.parse(
                "Tra 0109732442, 0106235097, 0109083734 lọc công ty ở Hà Nội rồi xuất Excel"
        ).orElseThrow();
        assertEquals(3, plan.steps().size());
        assertEquals(StepType.LOOKUP_BUSINESS, plan.steps().get(0).type());
        assertEquals(3, plan.steps().get(0).codes().size());
        assertEquals(StepType.FILTER_BUSINESS, plan.steps().get(1).type());
        assertEquals(StepType.PREPARE_EXPORT, plan.steps().get(2).type());
        assertEquals("XLSX", plan.steps().get(2).exportFormat());
        assertEquals(ExportScope.FILTERED, plan.steps().get(2).exportScope());
    }

    @Test
    void parsesStandaloneExportRequests() {
        var previous = AiToolIntentParser.parse("Xuất kết quả vừa lọc ra Excel").orElseThrow();
        assertEquals(1, previous.steps().size());
        assertEquals(StepType.PREPARE_EXPORT, previous.steps().get(0).type());
        assertEquals(ExportScope.FILTERED, previous.steps().get(0).exportScope());

        var auto = AiToolIntentParser.parse("Xuất Excel cho tôi").orElseThrow();
        assertEquals(1, auto.steps().size());
        assertEquals(StepType.PREPARE_EXPORT, auto.steps().get(0).type());
        assertEquals(ExportScope.AUTO, auto.steps().get(0).exportScope());

        var root = AiToolIntentParser.parse("Xuất danh sách gốc ra Excel").orElseThrow();
        assertEquals(StepType.PREPARE_EXPORT, root.steps().get(0).type());
        assertEquals(ExportScope.ROOT, root.steps().get(0).exportScope());

        var filtered = AiToolIntentParser.parse("Xuất các công ty vừa lọc ra Excel").orElseThrow();
        assertEquals(StepType.PREPARE_EXPORT, filtered.steps().get(0).type());
        assertEquals(ExportScope.FILTERED, filtered.steps().get(0).exportScope());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Lọc công ty ở Hà Nội rồi xuất Excel",
            "Xuất các công ty ở Hà Nội ra Excel",
            "Xuất file Excel các công ty ở Hà Nội",
            "Từ danh sách gốc, lọc công ty ở Hà Nội rồi xuất Excel",
            "Loc cong ty o Ha Noi roi xuat Excel",
            "Trong số đó chỉ lấy công ty đang hoạt động rồi xuất Excel",
            "Xuất ở Hà Nội ra Excel",
            "Lọc đang hoạt động rồi xuất Excel",
            "Chỉ lấy ở Hà Nội rồi xuất Excel"
    })
    void parsesFilterBeforeOrAfterExportAndWithoutDiacritics(String input) {
        var plan = AiToolIntentParser.parse(input).orElseThrow();
        assertEquals(2, plan.steps().size(), "Expected FILTER_BUSINESS + PREPARE_EXPORT for: " + input);
        assertEquals(StepType.FILTER_BUSINESS, plan.steps().get(0).type());
        assertEquals(StepType.PREPARE_EXPORT, plan.steps().get(1).type());
        assertEquals(ExportScope.FILTERED, plan.steps().get(1).exportScope());
    }

    @Test
    void detectsInputScopeForRootAndFollowUpFilters() {
        var rootPlan = AiToolIntentParser.parse("Từ danh sách gốc, lọc công ty ở Hà Nội rồi xuất Excel").orElseThrow();
        assertEquals(ExportScope.ROOT, rootPlan.steps().get(0).exportScope());

        var followUpPlan = AiToolIntentParser.parse("Trong số đó chỉ lấy công ty đang hoạt động rồi xuất Excel").orElseThrow();
        assertEquals(ExportScope.FILTERED, followUpPlan.steps().get(0).exportScope());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Tra MST cá nhân 0123456789 rồi xuất Excel",
            "Tra số điện thoại 0912345678 rồi xuất Excel",
            "Tra CCCD 012345678901 rồi xuất Excel",
            "Xuất danh sách các file cá nhân ra Excel",
            "Xuất danh sách tài khoản người dùng ra Excel",
            "Xuất danh sách hóa đơn ra Excel",
            "Xuất danh sách nhân viên ra Excel",
            "Xuất danh sách khách hàng ra Excel",
            "Xuất bảng lương tháng 12 ra Excel",
            "Xuất danh sách nhân viên của các công ty ở Hà Nội ra Excel",
            "Xuất danh sách hóa đơn của các công ty ở Hà Nội ra Excel",
            "Xuất danh sách khách hàng của các doanh nghiệp ở Hà Nội ra Excel",
            "Xuất bảng lương của các công ty đang hoạt động ra Excel",
            "Tra MST 0109732442 rồi xuất danh sách hóa đơn ra Excel",
            "Tra MST 0109732442, xuất danh sách nhân viên ra Excel"
    })
    void blocksUnsupportedOrPersonalSourcesNeverCallingBusinessLookupOrExport(String input) {
        var plan = AiToolIntentParser.parse(input).orElseThrow();
        assertEquals(1, plan.steps().size());
        assertEquals(StepType.UNSUPPORTED_DATA_SOURCE, plan.steps().get(0).type(),
                "Must NOT route to LOOKUP_BUSINESS or PREPARE_EXPORT for: " + input);
    }

    @Test
    void scopeWordsNeverProveNumericCodeIsBusinessMst() {
        for (String input : new String[]{
                "Tra 0912345678 rồi xuất Excel",
                "Tra tất cả số 0912345678 rồi xuất Excel",
                "Tra toàn bộ 0912345678 rồi xuất Excel"
        }) {
            var plan = AiToolIntentParser.parse(input).orElseThrow();
            assertEquals(1, plan.steps().size());
            assertEquals(StepType.CLARIFY_REQUEST, plan.steps().get(0).type(),
                    "Scope words must NOT classify bare number as BUSINESS_MST: " + input);
        }
    }

    @Test
    void personalFilesRefusalMentionsFilesNotPersonalTaxCode() {
        var plan = AiToolIntentParser.parse("Xuất danh sách các file cá nhân ra Excel").orElseThrow();
        assertEquals(StepType.UNSUPPORTED_DATA_SOURCE, plan.steps().get(0).type());
        String msg = plan.steps().get(0).filterText();
        assertTrue(msg.contains("tệp cá nhân"), "Expected personal files message, got: " + msg);
        assertFalse(msg.contains("MST cá nhân"), "Must NOT mention MST cá nhân for personal files query: " + msg);
    }

    @Test
    void clarifiesInsteadOfDroppingUnparseableFilterCondition() {
        var plan = AiToolIntentParser.parse("Xuất các công ty có mã ngành xây dựng ra Excel").orElseThrow();
        // Either FILTER_BUSINESS (which halts with unsupportedCriteria) or CLARIFY_REQUEST — NEVER bare PREPARE_EXPORT
        assertNotEquals(StepType.PREPARE_EXPORT, plan.steps().get(0).type());
    }

    @Test
    void detectsUnsupportedWordAndPdfGracefully() {
        var word = AiToolIntentParser.parse("Xuất danh sách ra Word giúp tôi").orElseThrow();
        assertEquals(StepType.UNSUPPORTED_EXPORT_FORMAT, word.steps().get(0).type());
        assertEquals("DOCX", word.steps().get(0).exportFormat());

        var pdf = AiToolIntentParser.parse("Xuất báo cáo ra PDF").orElseThrow();
        assertEquals(StepType.UNSUPPORTED_EXPORT_FORMAT, pdf.steps().get(0).type());
        assertEquals("PDF", pdf.steps().get(0).exportFormat());
    }

    @Test
    void ignoresNegativeOrExplanatoryQuestions() {
        assertTrue(AiToolIntentParser.parse("File Excel là gì?").isEmpty());
        assertTrue(AiToolIntentParser.parse("Không xuất Excel nữa").isEmpty());
        assertTrue(AiToolIntentParser.parse("Chức năng xuất Excel ở đâu?").isEmpty());
        assertTrue(AiToolIntentParser.parse("Hôm nay tôi đã tải lên bao nhiêu file PDF?").isEmpty());
    }
}
