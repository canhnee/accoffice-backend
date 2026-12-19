package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.util.regex.Pattern;

/** Choose only known, read-only lookups. No endpoint or user ID comes from model text. */
record ChatRoute(Kind kind, String code) {
    enum Kind { CHAT, DOCUMENTS, BHXH, BUSINESS, PERSONAL, ASK_TAX, ASK_PERSONAL, ASK_ONE, VAT, INVOICE_SAMPLES, INVOICE_LOOKUP }
    private static final Pattern CODE = Pattern.compile("(?<![\\p{L}\\d-])(?:\\d{12}|\\d{10}(?:-\\d{3})?)(?![\\p{L}\\d-])");
    private static final Pattern TAX = words("mst|ma so thue|ma thue|ma so doanh nghiep|ma so dn|cccd|can cuoc");
    private static final Pattern COMPANY = words("doanh nghiep|cong ty|cty|chi nhanh");
    private static final Pattern PERSONAL = words("ca nhan|tncn|cccd|can cuoc");
    private static final Pattern LOOKUP = words("tra|tra cuu|tim|kiem tra|thong tin|check|xem|tim ho");
    private static final Pattern DOCUMENTS = words("noi bo|tai lieu|quy trinh|quy che|ben minh|cong ty minh|cong ty chung ta|quy dinh cong ty|quy dinh cua cong ty|so tay|bieu mau|mau don|bai huong dan|chinh sach cong ty|cong van|chinh sach noi bo|quyet dinh so|theo file|trong file|trong tep|file pdf|file docx|helix|accoffice");
    private static final Pattern SOFTWARE = words("usb|ky so|token|chu ky so|driver|itaxviewer|etax|bo cai");
    private static final Pattern SUPPORT = words("loi|khong|chua|cai dat|huong dan|khac phuc|xu ly|khong thay");
    private static final Pattern INSURANCE = words("bhxh|bao hiem xa hoi");
    private static final Pattern AREA = words("ma co quan|co quan|ma cq|dia ban|phuong|thi tran|xa|tinh|thanh pho|tra cuu|ma bhxh");
    private static Pattern words(String terms) { return Pattern.compile("\\b(?:" + terms + ")\\b"); }

    boolean usesKnowledge() { return kind == Kind.DOCUMENTS || kind == Kind.BHXH; }
    static ChatRoute of(Kind kind) { return new ChatRoute(kind, ""); }

    static boolean followUp(String text) {
        return AiKnowledgeService.fold(text).matches("^(the |vay |con |roi |neu van |toi da |bao nhieu|truong hop |sau do |phan tram|nhu vay ).*");
    }

    static ChatRoute choose(AiChatService.Send input, String previous) {
        String text = input.content().strip();
        String q = AiKnowledgeService.fold(text.replaceAll("(?iu)\\btrả\\s+lời\\b", ""));
        var mode = input.mode();
        if (mode == AiChatService.Mode.GENERAL) return of(Kind.CHAT);
        if (mode == AiChatService.Mode.INTERNAL) return of(Kind.DOCUMENTS);
        if (q.matches(".*\\b(khong|dung) (tra cuu|goi api|tim kiem|tra mst)\\b.*")) return of(Kind.CHAT);
        var match = CODE.matcher(text);
        boolean hasCode = match.find();
        if (hasCode && match.group().equals(text)) {
            String prev = AiKnowledgeService.fold(previous);
            if (TAX.matcher(prev).find() && LOOKUP.matcher(prev).find() && !CODE.matcher(previous).find()) q = prev;
        }
        boolean personal = PERSONAL.matcher(q).find();
        boolean tax = TAX.matcher(q).find();
        if (hasCode && (tax || (COMPANY.matcher(q).find()
                && !q.matches(".*\\b(dien thoai|sdt|so tai khoan|hoa don|don hang)\\b.*")))) {
            String code = match.group();
            if (match.find()) return of(Kind.ASK_ONE);
            if (personal && code.contains("-")) return of(Kind.ASK_PERSONAL);
            if (!personal && code.length() == 12) return of(Kind.ASK_TAX);
            return new ChatRoute(personal ? Kind.PERSONAL : Kind.BUSINESS, code);
        }
        if (q.matches(".*\\b(vat|gtgt)\\b.*") && (text.contains("%") || q.matches(".*\\b(tinh|tach)\\b.*"))
                && q.matches(".*[0-9].*")) return of(Kind.VAT);
        if (q.matches(".*\\b(tk01|tra cuu hoa don|tra hoa don|kiem tra hoa don so)\\b.*")
                && !q.contains("mau") && !q.contains("cach")) return of(Kind.INVOICE_LOOKUP);
        if (mode == null && !input.useKnowledge()) return of(Kind.CHAT);
        if (INSURANCE.matcher(AiKnowledgeService.fold(previous)).find()
                && (q.matches("(xa|phuong|thi tran|tinh|thanh pho) .+") || q.matches("[0-9]{3,9}")))
            return new ChatRoute(Kind.BHXH, q.matches("[0-9]+") ? "ma co quan bhxh " + text : previous + " " + text);
        if (q.contains("mau hoa don") || q.contains("bao gia hoa don") || q.contains("album hoa don"))
            return of(Kind.INVOICE_SAMPLES);
        if (DOCUMENTS.matcher(q).find() || (SOFTWARE.matcher(q).find() && SUPPORT.matcher(q).find()))
            return of(Kind.DOCUMENTS);
        if (tax && LOOKUP.matcher(q).find() && !q.contains("la gi") && !q.matches(".*\\b(cach|lam sao|o dau|nhu the nao)\\b.*"))
            return of(personal ? Kind.ASK_PERSONAL : Kind.ASK_TAX);
        if (INSURANCE.matcher(q).find() && (AREA.matcher(q.replace("bao hiem xa hoi","bhxh")).find() || q.matches(".*[0-9]{3,9}.*")))
            return of(Kind.BHXH);
        return of(mode == null && input.useKnowledge() ? Kind.DOCUMENTS : Kind.CHAT);
    }
}
