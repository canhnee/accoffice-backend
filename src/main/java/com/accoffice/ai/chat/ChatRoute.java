package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** Choose only known, read-only lookups. No endpoint or user ID comes from model text. */
public record ChatRoute(Kind kind, String code, List<String> businessCodes,
                        ConversationFilterTool.PersonalFileCriteria fileCriteria, List<LocalReadPlan.Step> steps) {
    ChatRoute(Kind kind, String code, List<String> businessCodes, ConversationFilterTool.PersonalFileCriteria fileCriteria) {
        this(kind, code, businessCodes, fileCriteria, List.of());
    }
    ChatRoute(Kind kind, String code, List<String> businessCodes) { this(kind, code, businessCodes, null); }
    ChatRoute(Kind kind, String code) { this(kind, code, List.of()); }
    public static final int MAX_BUSINESS_CODES = 10;

    enum Kind { CHAT, DOCUMENTS, BHXH, BUSINESS, BUSINESS_FILTER, PERSONAL, ASK_TAX, ASK_PERSONAL, ASK_ONE, ASK_IDENTIFIER, TOO_MANY_CODES, VAT, INVOICE_NAVIGATION, FEATURE_NAVIGATION, PERSONAL_FILES, FILE_SCOPE, MY_USAGE, USAGE_SCOPE, INVOICE_SAMPLES, INVOICE_LOOKUP, WORKFLOW, LOCAL_PLAN }
    private static final Pattern CODE = Pattern.compile("(?<![\\p{L}\\d-])(?:\\d{12}|\\d{10}(?:-\\d{3})?)(?![\\p{L}\\d-])");
    private static final Pattern TAX = words("mst|ma so thue|ma thue|ma so doanh nghiep|ma so dn|cccd|can cuoc");
    private static final Pattern COMPANY = words("doanh nghiep|cong ty|cty|chi nhanh");
    private static final Pattern PERSONAL = words("ca nhan|tncn|cccd|can cuoc");
    private static final Pattern LOOKUP = words("tra|tra cuu|tim|kiem tra|thong tin|check|xem|tim ho");
    private static final Pattern INVOICE_ALBUM = words("mau hoa don|mau hd|album hoa don|bao gia hoa don");
    private static final Pattern NAVIGATION = words("o dau|cho nao|muc nao|tab nao|vao dau|mo dau|nam dau|duong dan|dan toi|dan minh|mo giup|cach vao|lam sao de vao|bam vao dau|bam o dau|tim o dau");
    private static final Pattern FEATURE_STATUS_ASK = words("da co chuc nang|co chuc nang|chua trien khai|da trien khai|da ho tro|co ho tro|ho tro tinh nang|co tinh nang");
    private static final Pattern FILES = words("file|files|tep|tap tin|tai lieu");
    private static final Pattern COUNT = words("bao nhieu|may file|may tep|may tap tin|may tai lieu|so luong|tong so|dem|thong ke");
    private static final Pattern MY_STORAGE = words("toi|minh|to|em|ca nhan|da luu|da tai len|kho rieng|tai khoan nay|thung rac|tep tam|file tam");
    private static final Pattern DIFFERENT_SCOPE = words("kho chung|dung chung|noi bo|nguoi khac|tat ca tai khoan|cong ty|cua ban|cua anh|cua chi|cua user|cua admin|cua ke toan|cua ho");
    private static final Pattern CAPACITY_ASK = words("toi da bao nhieu|gioi han|moi lan|mot lan|cung luc|co the luu|duoc phep");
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

    private static final Pattern OTHER_NUMBER = words("dien thoai|sdt|so tai khoan|stk|ma don hang|so hoa don");
    private static final Pattern NO_LOOKUP = words("khong tra cuu|dung tra cuu|khong goi api|dung goi api|khong tra mst|dung tra mst|khong tim kiem|dung tim kiem");

    static boolean codesOnly(String text) {
        return CODE.matcher(text).find() && CODE.matcher(text).replaceAll("").matches("[\\s,;.]*");
    }

    private static final Pattern USAGE = words("han muc|quota|luot hoi|luot chat|luot ocr|luot ai|token|hoi them|con may luot|con bao nhieu luot");
    private static final Pattern OTHER_ACCOUNT = words("nguoi khac|tai khoan khac|tat ca tai khoan|toan bo|cua ban|cua anh|cua chi|cua user|cua admin|cua ho|cua ke toan");
    private static final Pattern HISTORY_PERIOD = words("hom qua|thang|tuan|nam nay|nam ngoai|quy nay|tu ngay");

    static ChatRoute usageScope(String text) {
        String q = AiKnowledgeService.fold(text);
        return of(OTHER_ACCOUNT.matcher(q).find() || HISTORY_PERIOD.matcher(q).find()
                || ConversationFilterTool.hasExplicitDate(text) ? Kind.USAGE_SCOPE : Kind.MY_USAGE);
    }

    static ChatRoute personalScope(String q) {
        return of(DIFFERENT_SCOPE.matcher(q).find() || OTHER_ACCOUNT.matcher(q).find() ? Kind.FILE_SCOPE : Kind.PERSONAL_FILES);
    }

    static boolean canContinue(String text) {
        return !NO_LOOKUP.matcher(AiKnowledgeService.fold(text)).find();
    }

    static ChatRoute choose(AiChatService.Send input, String previous) {
        String text = input.content().strip();
        String q = AiKnowledgeService.fold(text.replaceAll("(?iu)\\btrả\\s+lời\\b", ""));
        var mode = input.mode();
        if (mode == AiChatService.Mode.GENERAL) return of(Kind.CHAT);
        if (mode == AiChatService.Mode.INTERNAL) return of(Kind.DOCUMENTS);
        if (NO_LOOKUP.matcher(q).find()) return of(Kind.CHAT);
        if (com.accoffice.ai.orchestrator.AiToolIntentParser.parse(text).isPresent()) {
            return new ChatRoute(Kind.WORKFLOW, text);
        }
        List<String> codes = CODE.matcher(text).results().map(MatchResult::group).distinct().toList();
        boolean bare = codesOnly(text);
        if (bare) {
            String prev = AiKnowledgeService.fold(previous);
            if (NO_LOOKUP.matcher(prev).find() || OTHER_NUMBER.matcher(prev).find()
                    || prev.contains("la gi") || !((TAX.matcher(prev).find() || COMPANY.matcher(prev).find())
                    && (LOOKUP.matcher(prev).find() || CODE.matcher(previous).find()))) {
                return of(Kind.ASK_IDENTIFIER);
            }
            q = prev;
        }
        boolean personal = PERSONAL.matcher(q).find();
        boolean tax = TAX.matcher(q).find();
        if (!codes.isEmpty() && (tax || (COMPANY.matcher(q).find()
                && !q.matches(".*\\b(hoa don|don hang)\\b.*")))) {
            if (OTHER_NUMBER.matcher(q).find()) return of(tax ? Kind.ASK_TAX : Kind.CHAT);
            String code = codes.get(0);
            if (personal) {
                if (codes.size() > 1) return of(Kind.ASK_ONE);
                return code.contains("-") ? of(Kind.ASK_PERSONAL) : new ChatRoute(Kind.PERSONAL, code);
            }
            if (codes.stream().anyMatch(c -> c.length() == 12)) return of(Kind.ASK_TAX);
            if (codes.size() > MAX_BUSINESS_CODES) return of(Kind.TOO_MANY_CODES);
            return new ChatRoute(Kind.BUSINESS, code, codes);
        }
        if (q.matches(".*\\b(vat|gtgt)\\b.*") && (text.contains("%") || q.matches(".*\\b(tinh|tach)\\b.*"))
                && q.matches(".*[0-9].*")) return of(Kind.VAT);
        if (q.matches(".*\\b(tk01|tra cuu hoa don|tra hoa don|kiem tra hoa don so)\\b.*")
                && !q.contains("mau") && !q.contains("cach")
                && !NAVIGATION.matcher(q).find() && !FEATURE_STATUS_ASK.matcher(q).find()) return of(Kind.INVOICE_LOOKUP);
        if (mode == null && !input.useKnowledge()) return of(Kind.CHAT);
        if (INVOICE_ALBUM.matcher(q).find() && NAVIGATION.matcher(q).find())
            return of(Kind.INVOICE_NAVIGATION);
        if ((NAVIGATION.matcher(q).find() || FEATURE_STATUS_ASK.matcher(q).find())
                && !q.contains("la gi")
                && !q.matches(".*\\b(xa|phuong|thi tran)\\b.*")
                && !q.matches(".*\\b\\d{3,9}\\b.*")
                && AccOfficeCatalog.hasLikelyMatch(text)) {
            return new ChatRoute(Kind.FEATURE_NAVIGATION, text);
        }
        if (mode == AiChatService.Mode.AUTO && USAGE.matcher(q).find()
                && q.matches(".*\\b(luot|token|chat|ocr|ai|hoi them)\\b.*")
                && q.matches(".*\\b(toi|minh|em|con|da dung|da su dung|bao nhieu|may luot|hom nay|kiem tra)\\b.*")
                && !q.matches(".*\\b(la gi|cach|huong dan|thiet lap|cau hinh|thay doi|tang|giam)\\b.*"))
            return usageScope(text);
        if (mode == AiChatService.Mode.AUTO && q.matches(".*\\b(kho cua toi|kho ca nhan|kho rieng cua minh)\\b.*")
                && q.matches(".*\\b(co gi|co nhung gi|chua gi|chua nhung gi|bao nhieu)\\b.*"))
            return personalScope(q);
        if (FILES.matcher(q).find() && COUNT.matcher(q).find()
                && !CAPACITY_ASK.matcher(q).find()
                && (MY_STORAGE.matcher(q).find()
                    || DIFFERENT_SCOPE.matcher(q).find()
                    || !ConversationFilterTool.parsePersonalFileCriteria(text, java.time.LocalDate.now(ConversationFilterTool.VN_ZONE)).fileTypes().isEmpty()
                    || ConversationFilterTool.hasExplicitDate(text))) {
            return personalScope(q);
        }
        if (ConversationFilterTool.isBusinessFollowUpQuestion(text)) {
            return new ChatRoute(Kind.BUSINESS_FILTER, text);
        }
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
