package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Parse only amounts and rates actually present in the user's question. */
final class VatTool {
    private static final Pattern PERCENT = Pattern.compile("(?<![\\d.,-])([0-9]+)\\s*%");
    private static final Pattern MONEY = Pattern.compile("(?<![\\d.,-])(\\d{1,3}(?:[., ]\\d{3})+|\\d+(?:[.,]\\d{1,2})?)\\s*(triệu|trieu|tr|nghìn|nghin|ngàn|ngan|k|tỷ|ty)?", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String ASK = "Bạn nhập một số tiền VND, thuế suất (0%, 5%, 8% hoặc 10%) và cho biết số tiền đã gồm VAT chưa nhé.";

    private record Input(BigDecimal amount, boolean reverse, String rate, String second) {}
    private record Result(BigDecimal vat, BigDecimal total, String text) {}

    static boolean followUp(String text) {
        return text.strip().matches("(?iu)(?:còn|con|thế|the|vậy|vay)\\s+(?:vat\\s+)?\\d{1,3}\\s*%(?:\\s+(?:thì sao|thi sao))?\\s*[?!.]*");
    }

    static String calculate(String text) {
        return calculate(text, "");
    }

    static String calculate(String text, String base) {
        if (!base.isEmpty()) {
            var previous = parse(base);
            var rate = PERCENT.matcher(text);
            if (previous == null || !followUp(text) || !rate.find() || !valid(rate.group(1))) return ASK;
            return render(previous.amount(), previous.reverse(), rate.group(1)).text();
        }
        Input input = parse(text);
        if (input == null) return ASK;
        var first = render(input.amount(), input.reverse(), input.rate());
        if (input.second() == null) return first.text();
        var second = render(input.amount(), input.reverse(), input.second());
        var format = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
        return first.text() + "\n\n" + second.text()
                + "\n\nChênh lệch (" + input.second() + "% − " + input.rate() + "%)"
                + "\n- VAT: " + format.format(second.vat().subtract(first.vat())) + " đ"
                + "\n- Tổng: " + format.format(second.total().subtract(first.total())) + " đ";
    }

    static boolean validFollowUp(String text) {
        var rate = PERCENT.matcher(text);
        return followUp(text) && rate.find() && valid(rate.group(1));
    }

    private static boolean valid(String rate) {
        return rate.matches("0|5|8|10");
    }

    private static Input parse(String text) {
        var rates = PERCENT.matcher(text);
        if (!rates.find()) return null;
        String rate = rates.group(1);
        boolean compare = AiKnowledgeService.fold(text).matches(".*\\bso sanh\\b.*");
        String second = rates.find() ? rates.group(1) : null;
        if (!valid(rate) || compare != (second != null) || rates.find()
                || (compare && (!valid(second) || second.equals(rate)))) return null;
        String rest = rates.replaceAll(" ");
        if (rest.contains("%")) return null;
        var amounts = MONEY.matcher(rest);
        if (!amounts.find()) return null;
        String raw = amounts.group(1);
        String unit = AiKnowledgeService.fold(amounts.group(2));
        if (amounts.find() || raw.length() > 24) return null;
        if (raw.matches("\\d{1,3}([., ]\\d{3})+")) raw = raw.replaceAll("[., ]", "");
        BigDecimal amount = new BigDecimal(raw.replace(',', '.')).movePointRight(switch (unit) {
            case "trieu", "tr" -> 6;
            case "nghin", "ngan", "k" -> 3;
            case "ty" -> 9;
            default -> 0;
        });
        if (amount.stripTrailingZeros().scale() > 0 || amount.signum() <= 0 || amount.precision() > 15) return null;
        String q = AiKnowledgeService.fold(text);
        boolean reverse = q.matches(".*\\b(tach|sau thue|da gom|da bao gom|da co vat|da co thue|gom ca vat)\\b.*");
        return new Input(amount, reverse, rate, second);
    }

    private static Result render(BigDecimal amount, boolean reverse, String rate) {
        BigDecimal r = new BigDecimal(rate).movePointLeft(2);
        BigDecimal net = reverse ? amount.divide(BigDecimal.ONE.add(r), 0, RoundingMode.HALF_UP) : amount;
        BigDecimal vat = net.multiply(r).setScale(0, RoundingMode.HALF_UP);
        boolean rounding = reverse && net.add(vat).compareTo(amount) != 0;
        if (reverse) vat = amount.subtract(net);
        var format = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
        String text = "Tính VAT " + rate + "% · " + (reverse ? "Giá nhập đã gồm thuế" : "Giá nhập chưa gồm thuế")
                + "\n- Trước thuế: " + format.format(net) + " đ\n- Thuế VAT: " + format.format(vat)
                + " đ\n- Tổng: " + format.format(net.add(vat)) + " đ"
                + (rounding ? "\nChênh 1 đồng do làm tròn, cần đối chiếu hóa đơn." : "");
        return new Result(vat, net.add(vat), text);
    }
}
