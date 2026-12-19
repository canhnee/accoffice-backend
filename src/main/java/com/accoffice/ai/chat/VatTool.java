package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Parse only amounts and rates actually present in the user's question. */
final class VatTool {
    private static final Pattern PERCENT = Pattern.compile("(?<![\\d.,])([0-9]+)\\s*%");
    private static final Pattern MONEY = Pattern.compile("(?<![\\d.,-])(\\d{1,3}(?:[., ]\\d{3})+|\\d+(?:[.,]\\d{1,2})?)\\s*(triệu|trieu|tr|nghìn|nghin|ngàn|ngan|k|tỷ|ty)?", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String ASK = "Bạn nhập một số tiền VND, thuế suất (0%, 5%, 8% hoặc 10%) và cho biết số tiền đã gồm VAT chưa nhé.";

    static String calculate(String text) {
        var rates = PERCENT.matcher(text);
        if (!rates.find()) return ASK;
        String rate = rates.group(1);
        if (rates.find() || !rate.matches("0|5|8|10")) return ASK;
        var amounts = MONEY.matcher(rates.replaceAll(" "));
        if (!amounts.find()) return ASK;
        String raw = amounts.group(1);
        String unit = AiKnowledgeService.fold(amounts.group(2));
        if (amounts.find() || raw.length() > 24) return ASK;
        if (raw.matches("\\d{1,3}([., ]\\d{3})+")) raw = raw.replaceAll("[., ]", "");
        BigDecimal amount = new BigDecimal(raw.replace(',', '.')).movePointRight(switch (unit) {
            case "trieu", "tr" -> 6;
            case "nghin", "ngan", "k" -> 3;
            case "ty" -> 9;
            default -> 0;
        });
        if (amount.stripTrailingZeros().scale() > 0 || amount.signum() <= 0 || amount.precision() > 15) return ASK;
        String q = AiKnowledgeService.fold(text);
        boolean reverse = q.matches(".*\\b(tach|sau thue|da gom|da bao gom|da co vat|da co thue|gom ca vat)\\b.*");
        BigDecimal r = new BigDecimal(rate).movePointLeft(2);
        BigDecimal net = reverse ? amount.divide(BigDecimal.ONE.add(r), 0, RoundingMode.HALF_UP) : amount;
        BigDecimal vat = net.multiply(r).setScale(0, RoundingMode.HALF_UP);
        boolean rounding = reverse && net.add(vat).compareTo(amount) != 0;
        if (reverse) vat = amount.subtract(net);
        var format = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
        return "Tính VAT " + rate + "% · " + (reverse ? "Giá nhập đã gồm thuế" : "Giá nhập chưa gồm thuế")
                + "\n- Trước thuế: " + format.format(net) + " đ\n- Thuế VAT: " + format.format(vat)
                + " đ\n- Tổng: " + format.format(net.add(vat)) + " đ"
                + (rounding ? "\nChênh 1 đồng do làm tròn, cần đối chiếu hóa đơn." : "");
    }
}
