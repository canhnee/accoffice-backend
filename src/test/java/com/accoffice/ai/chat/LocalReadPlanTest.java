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
}
