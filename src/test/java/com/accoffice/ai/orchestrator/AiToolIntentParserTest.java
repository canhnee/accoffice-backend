package com.accoffice.ai.orchestrator;

import com.accoffice.ai.orchestrator.OrchestratorContracts.ExportScope;
import com.accoffice.ai.orchestrator.OrchestratorContracts.StepType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AiToolIntentParserTest {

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
        var auto = AiToolIntentParser.parse("Xuất Excel cho tôi").orElseThrow();
        assertEquals(1, auto.steps().size());
        assertEquals(StepType.PREPARE_EXPORT, auto.steps().get(0).type());
        assertEquals(ExportScope.AUTO, auto.steps().get(0).exportScope());

        var root = AiToolIntentParser.parse("Xuất danh sách gốc ra Excel").orElseThrow();
        assertEquals(ExportScope.ROOT, root.steps().get(0).exportScope());

        var filtered = AiToolIntentParser.parse("Xuất các công ty vừa lọc ra Excel").orElseThrow();
        assertEquals(ExportScope.FILTERED, filtered.steps().get(0).exportScope());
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
    }

    @Test
    void parsesFollowUpFilterAndExport() {
        var plan = AiToolIntentParser.parse("Lọc công ty ở Hà Nội rồi xuất Excel").orElseThrow();
        assertEquals(2, plan.steps().size());
        assertEquals(StepType.FILTER_BUSINESS, plan.steps().get(0).type());
        assertEquals(StepType.PREPARE_EXPORT, plan.steps().get(1).type());
        assertEquals(ExportScope.FILTERED, plan.steps().get(1).exportScope());
    }
}
