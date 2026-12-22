package com.accoffice.ai.chat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatRouteTest {
    @ParameterizedTest
    @CsvSource({
        "Tôi lưu được mấy tài liệu rồi?,PERSONAL_FILES",
        "Kho của tôi đang chứa những gì?,PERSONAL_FILES",
        "Đếm hộ tôi số tệp đã tải lên,PERSONAL_FILES",
        "Có bao nhiêu file trong tài khoản này nhỉ?,PERSONAL_FILES",
        "Hôm nay tôi còn mấy lượt chat?,MY_USAGE",
        "Tôi còn bao nhiêu token?,MY_USAGE",
        "Tôi đã dùng bao nhiêu lượt OCR tháng này?,USAGE_SCOPE",
        "Hôm nay còn bao nhiêu lượt chat của admin?,USAGE_SCOPE",
        "tính năng mẫu hóa đơn ở đâu,INVOICE_NAVIGATION", "mau hoa don o muc nao,INVOICE_NAVIGATION",
        "album mẫu hóa đơn ở chỗ nào,INVOICE_NAVIGATION", "tìm mẫu hóa đơn MISA,INVOICE_SAMPLES",
        "tôi đã lưu bao nhiêu file rồi?,PERSONAL_FILES", "đếm số lượng tệp của tôi,PERSONAL_FILES",
        "minh da tai len may file,PERSONAL_FILES", "tôi có bao nhiêu file trong kho chung,FILE_SCOPE",
        "tôi có thể lưu bao nhiêu file,CHAT", "hôm nay tôi đã tải lên bao nhiêu file,PERSONAL_FILES",
        "Hôm nay tôi đã tải lên bao nhiêu file PDF?,PERSONAL_FILES",
        "Hôm nay tôi tải bao nhiêu file MP4?,PERSONAL_FILES",
        "Bao nhiêu file PDF và Word?,PERSONAL_FILES",
        "Bao nhiêu file không phải PDF?,PERSONAL_FILES",
        "Hôm nay tôi có bao nhiêu file trừ PDF?,PERSONAL_FILES",
        "Tôi đã lưu trữ bao nhiêu file PDF?,PERSONAL_FILES",
        "Tôi đã lưu trữ bao nhiêu file trừ PDF?,PERSONAL_FILES",
        "Hôm nay tôi có bao nhiêu file ảnh không phải PNG?,PERSONAL_FILES",
        "Hôm nay tôi có bao nhiêu file video không phải MP4?,PERSONAL_FILES",
        "Bao nhiêu file từ 01/12 đến 21/12?,PERSONAL_FILES",
        "Từ 01/12 đến 21/12 tôi tải bao nhiêu file?,PERSONAL_FILES",
        "Trong số đó công ty nào ở Hà Nội?,BUSINESS_FILTER",
        "Công ty nào không ở Hà Nội?,BUSINESS_FILTER",
        "Trong danh sách gốc công ty nào ở Hà Nội nhưng không ở TP.HCM?,BUSINESS_FILTER",
        "Công ty nào ở Hà Nội hoặc Đà Nẵng?,BUSINESS_FILTER",
        "Công ty nào ở Hà Nội bị lỗi tra cứu?,BUSINESS_FILTER",
        "Trong số đó công ty nào ở Hà Nội đang hoạt động?,BUSINESS_FILTER",
        "DN nào ở Hà Nội?,BUSINESS_FILTER",
        "Trong danh sách trên mã nào lỗi?,BUSINESS_FILTER",
        "Tra cơ quan BHXH ở đâu?,FEATURE_NAVIGATION",
        "Chức năng nhập danh mục BHXH ở mục nào?,FEATURE_NAVIGATION",
        "SĐT công ty 0912345678,CHAT", "BHXH 00993,BHXH", "Máy mới cắm USB ký số mà không thấy thiết bị,DOCUMENTS", "PDF là gì,CHAT", "Xin chào,CHAT", "MST là gì?,CHAT", "MST là gì? Trả lời ngắn,CHAT", "Bên mình có mẫu hóa đơn nào của MISA?,INVOICE_SAMPLES", "Tra hóa đơn số 125,INVOICE_LOOKUP", "Tính VAT 8% cho 1 triệu,VAT", "Cách tính thuế VAT,CHAT", "BHXH là gì,CHAT",
        "Kiểm tra số điện thoại 0912345678,CHAT", "Tra cứu mã đơn 1234567890,CHAT",
        "Quy trình tạm ứng nội bộ,DOCUMENTS", "Theo file PDF này thì sao,DOCUMENTS",
        "Cơ quan BHXH phường An Bình,BHXH", "Tra MST,ASK_TAX", "tra mst 0101234567,BUSINESS",
        "ma so thue 0101234567-123,BUSINESS", "Tra CCCD 012345678901,PERSONAL",
        "MST cá nhân 0123456789,PERSONAL", "MST 0123456789 và 0123456788,BUSINESS",
        "Không tra cứu mst 0101234567,CHAT",
        "Gộp file PDF vào đâu,FEATURE_NAVIGATION",
        "Quản lý người dùng ở mục nào,FEATURE_NAVIGATION",
        "Chức năng ký số USB Token đã triển khai chưa,FEATURE_NAVIGATION",
        "Tra cứu TK01-MS ở chỗ nào,FEATURE_NAVIGATION"
    })
    void automatic(String text, ChatRoute.Kind kind) {
        assertEquals(kind, ChatRoute.choose(new AiChatService.Send(null,null,text,true,AiChatService.Mode.AUTO), "").kind());
    }

    @Test void explicitModesAndFollowup() {
        var code = new AiChatService.Send(null,null,"0101234567",true,AiChatService.Mode.AUTO);
        assertEquals(ChatRoute.Kind.BUSINESS, ChatRoute.choose(code,"Tra cứu MST").kind());
        assertEquals(ChatRoute.Kind.ASK_IDENTIFIER, ChatRoute.choose(code,"Xin chào").kind());
        for (var mode : new AiChatService.Mode[]{AiChatService.Mode.INTERNAL,AiChatService.Mode.GENERAL}) {
            var input = new AiChatService.Send(null,null,"Tra MST 0101234567",true,mode);
            assertEquals(mode == AiChatService.Mode.INTERNAL ? ChatRoute.Kind.DOCUMENTS : ChatRoute.Kind.CHAT,
                    ChatRoute.choose(input,"").kind());
        }
    }

    @Test void businessListAndCodeOnlyFollowup() {
        String batch = "tra cứu mst 0109732442\n0106235097\n0109083734";
        var route = auto(batch + ", 0109732442", "");
        assertEquals(java.util.List.of("0109732442","0106235097","0109083734"), route.businessCodes());
        assertEquals(java.util.List.of("0109732442"), auto("0109732442",batch).businessCodes());
        assertEquals(java.util.List.of("0109732442-001","0106235097"),
                auto("0109732442-001; 0106235097","Tra cứu MST").businessCodes());
        assertEquals(ChatRoute.Kind.PERSONAL, auto("0109732442","Tra MST cá nhân 0106235097").kind());
        assertEquals(ChatRoute.Kind.ASK_ONE, auto("tra MST cá nhân 0109732442, 0106235097","").kind());
        assertEquals(ChatRoute.Kind.ASK_TAX, auto("MST 0109732442, 012345678901","").kind());
        assertEquals(ChatRoute.Kind.ASK_IDENTIFIER, auto("0109732442","Không tra cứu MST").kind());
        assertEquals(ChatRoute.Kind.ASK_IDENTIFIER, auto("0109732442","MST là gì?").kind());
        assertTrue(auto("Tra MST 0109732442, SĐT 0912345678","").businessCodes().isEmpty());
        assertEquals(ChatRoute.Kind.TOO_MANY_CODES, auto("Tra mst "+java.util.stream.IntStream.range(0,11)
                .mapToObj(n -> String.valueOf(1000000000+n)).collect(java.util.stream.Collectors.joining(" ")),"").kind());
    }

    private ChatRoute auto(String text,String previous) {
        return ChatRoute.choose(new AiChatService.Send(null,null,text,true,AiChatService.Mode.AUTO),previous);
    }
}
