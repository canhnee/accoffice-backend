package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class LocalReadPlanTest {
    private static AiChatService.Send send(String text, AiChatService.Mode mode) {
        return new AiChatService.Send(null, null, text, false, mode);
    }

    @Test void manualModesAndSingleQuestionsKeepTheirRoutes() {
        String text = "Đếm tệp của tôi rồi xem tôi còn bao nhiêu lượt hỏi";
        for (var mode : List.of(AiChatService.Mode.INTERNAL, AiChatService.Mode.GENERAL))
            assertTrue(LocalReadPlan.parse(send(text, mode)).isEmpty());
        assertTrue(LocalReadPlan.parse(send("Tôi lưu được mấy tài liệu rồi?", AiChatService.Mode.AUTO)).isEmpty());
        assertTrue(LocalReadPlan.parse(send("Tra MST 0101234567 rồi xuất Excel", AiChatService.Mode.AUTO)).isEmpty());
    }

    @Test void noPartialPlanForUnsupportedStepsOrMoreThanThreeTasks() {
        for (String tail : List.of("xóa tệp", "tra MST 0101234567", "tính VAT 8% cho 1 triệu; đếm tệp của tôi")) {
            String text = "Đếm tệp của tôi sau đó cho biết tôi còn bao nhiêu lượt hỏi; " + tail;
            assertTrue(LocalReadPlan.parse(send(text, AiChatService.Mode.AUTO)).orElseThrow().steps().isEmpty());
        }
    }

    @Test void planArgumentsNeverChooseScopeAmountsOrOrder() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var fn = mapper.createObjectNode().put("name","plan_reads");
        var call = mapper.createObjectNode().put("type","function");
        call.set("function", fn);
        var calls = mapper.createArrayNode().add(call);
        for (String args : List.of("{\"steps\":[\"personal_files\",\"vat\"],\"amount\":900}",
                "{\"steps\":[\"personal_files\",\"my_usage\"],\"userId\":12}",
                "{\"steps\":[\"personal_files\",\"delete\"]}", "{\"steps\":[\"my_usage\"]}",
                "{\"steps\":[\"personal_files\",\"vat\"],\"steps\":[]}")) {
            fn.put("arguments", args);
            assertEquals("",AgentTool.decodePlan(calls,mapper,2).name());
        }
        var plan = LocalReadPlan.parse(send("Tình hình lưu trữ và suất AI của tôi", AiChatService.Mode.AUTO)).orElseThrow();
        assertTrue(LocalReadPlan.needsPlanner(plan.steps()));
        assertTrue(LocalReadPlan.validate(plan.steps(),"my_usage,personal_files").steps().isEmpty());
        assertEquals(2,LocalReadPlan.validate(plan.steps(),"personal_files,my_usage").steps().size());
        var other = LocalReadPlan.parse(send("Tình hình lưu trữ của admin rồi suất AI của tôi", AiChatService.Mode.AUTO)).orElseThrow();
        assertTrue(LocalReadPlan.validate(other.steps(),"personal_files,my_usage").steps().isEmpty());
    }
}
