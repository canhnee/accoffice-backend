package com.accoffice.ai.chat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VatToolTest {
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
