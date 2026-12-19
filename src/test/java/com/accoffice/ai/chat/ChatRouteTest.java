package com.accoffice.ai.chat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatRouteTest {
    @ParameterizedTest
    @CsvSource({
        "SĐT công ty 0912345678,CHAT", "BHXH 00993,BHXH", "Máy mới cắm USB ký số mà không thấy thiết bị,DOCUMENTS", "PDF là gì,CHAT", "Xin chào,CHAT", "MST là gì?,CHAT", "MST là gì? Trả lời ngắn,CHAT", "Bên mình có mẫu hóa đơn nào của MISA?,INVOICE_SAMPLES", "Tra hóa đơn số 125,INVOICE_LOOKUP", "Tính VAT 8% cho 1 triệu,VAT", "Cách tính thuế VAT,CHAT", "BHXH là gì,CHAT",
        "Kiểm tra số điện thoại 0912345678,CHAT", "Tra cứu mã đơn 1234567890,CHAT",
        "Quy trình tạm ứng nội bộ,DOCUMENTS", "Theo file PDF này thì sao,DOCUMENTS",
        "Cơ quan BHXH phường An Bình,BHXH", "Tra MST,ASK_TAX", "tra mst 0101234567,BUSINESS",
        "ma so thue 0101234567-123,BUSINESS", "Tra CCCD 012345678901,PERSONAL",
        "MST cá nhân 0123456789,PERSONAL", "MST 0123456789 và 0123456788,ASK_ONE",
        "Không tra cứu mst 0101234567,CHAT"
    })
    void automatic(String text, ChatRoute.Kind kind) {
        assertEquals(kind, ChatRoute.choose(new AiChatService.Send(null,null,text,true,AiChatService.Mode.AUTO), "").kind());
    }

    @Test void explicitModesAndFollowup() {
        var code = new AiChatService.Send(null,null,"0101234567",true,AiChatService.Mode.AUTO);
        assertEquals(ChatRoute.Kind.BUSINESS, ChatRoute.choose(code,"Tra cứu MST").kind());
        assertEquals(ChatRoute.Kind.CHAT, ChatRoute.choose(code,"Xin chào").kind());
        for (var mode : new AiChatService.Mode[]{AiChatService.Mode.INTERNAL,AiChatService.Mode.GENERAL}) {
            var input = new AiChatService.Send(null,null,"Tra MST 0101234567",true,mode);
            assertEquals(mode == AiChatService.Mode.INTERNAL ? ChatRoute.Kind.DOCUMENTS : ChatRoute.Kind.CHAT,
                    ChatRoute.choose(input,"").kind());
        }
    }
}
