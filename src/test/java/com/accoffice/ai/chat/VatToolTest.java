package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VatToolTest {
    @Test void compareOnlyExplicitDistinctRates() {
        String result = VatTool.calculate("So sánh VAT 10% và 8% cho 1 triệu");
        assertTrue(result.contains("Tổng: -20.000 đ"),result);
        String included = VatTool.calculate("So sánh VAT 8% và 10% cho 1.100.000 đã gồm VAT");
        assertTrue(included.contains("Tổng: 0 đ") && included.contains("VAT: 18.519 đ"),included);
        for (String question : new String[]{"So sánh VAT 8% 1 triệu", "So sánh VAT 8% và 8% cho 1 triệu",
                "So sánh VAT 8% và 6% cho 1 triệu", "So sánh VAT 8% và 10% cho 1 triệu và 2 triệu",
                "So sánh VAT 0% 8% 10% cho 1 triệu", "VAT 8% và 10% cho 1 triệu"})
            assertTrue(VatTool.calculate(question).startsWith("Bạn nhập"),question);
    }

    @Test void followUpRequiresValidOriginalAmountAndRate() {
        String prior = "Tách VAT 10% từ 1.100.000 đ";
        assertTrue(VatTool.calculate("Còn 8%?", prior).contains("1.018.519 đ"));
        assertTrue(VatTool.calculate("Còn 8%?", "VAT 6% 100").startsWith("Bạn nhập"));
        assertTrue(VatTool.calculate("Còn 7%?", prior).startsWith("Bạn nhập"));
        assertFalse(VatTool.followUp("Còn lãi vay 8%?"));
        assertFalse(VatTool.followUp("Còn 8% của 50 triệu?"));
    }

    @Test void forwardAndReverseMatchAccountingTools() {
        assertTrue(VatTool.calculate("Tính VAT 8% cho 1,5 triệu").contains("1.620.000 đ"));
        assertTrue(VatTool.calculate("Tách VAT 10% từ 1.100.000 đồng").contains("1.000.000 đ"));
        assertTrue(VatTool.calculate("Tính VAT 5% cho 10 đồng").contains("11 đ"));
    }

    @Test void noGuessingRatesOrMultipleAmounts() {
        for (String text : new String[]{"VAT 8%", "VAT 6% của 100000", "VAT 10% 100 và 200", "VAT 8% và 10% của 100"}) {
            assertTrue(VatTool.calculate(text).startsWith("Bạn nhập"), text);
        }
    }
}
