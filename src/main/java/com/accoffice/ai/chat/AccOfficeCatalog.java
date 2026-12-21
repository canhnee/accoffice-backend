package com.accoffice.ai.chat;

import com.accoffice.ai.rag.AiKnowledgeService;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authoritative catalog of AccOffice modules, routes, role permissions and implementation status.
 * Grounded directly against frontend navigation/routes so the assistant never invents paths or leaks admin routes.
 */
public final class AccOfficeCatalog {
    record FeatureEntry(
            String code,
            String name,
            String synonyms,
            String menuLocation,
            String path,
            boolean adminOnly,
            boolean implemented,
            String statusNote,
            String guideHint
    ) {}

    record Match(FeatureEntry entry, int score) {}

    private static final Pattern CHOICE_LINE = Pattern.compile("^\\s*([1-5])\\.\\s+\\*\\*([A-Z0-9-]+)\\*\\*");
    private static final Set<String> STOP_TOKENS = Set.of(
            "o", "dau", "cho", "nao", "muc", "tab", "vao", "mo", "nam", "duong", "dan", "toi", "minh",
            "giup", "cach", "lam", "sao", "de", "tim", "xem", "chuc", "nang", "tinh", "man", "hinh",
            "phan", "mem", "he", "thong", "accoffice", "co", "chua", "khong", "duoc", "hay", "la",
            "gi", "the", "voi", "cua", "em", "anh", "chi", "ban", "hoi", "muon", "can", "hoac", "va"
    );

    private static final List<FeatureEntry> ENTRIES = List.of(
            new FeatureEntry("DASH-001", "Tổng quan", "trang chu dashboard ghim cong cu lich su truy cap",
                    "Menu chính → Tổng quan", "/", false, true, "Sẵn sàng", ""),
            new FeatureEntry("AUTH-005", "Tài khoản & Đổi mật khẩu", "tai khoan doi mat khau ho so ca nhan dang xuat thiet bi",
                    "Góc trên bên phải → Tài khoản", "/account", false, true, "Sẵn sàng", ""),
            new FeatureEntry("AI-002", "Trợ lý AI", "tro ly ai chatbot hoi dap rag",
                    "Thanh điều hướng / Biểu tượng nổi góc phải → Trợ lý AI", "/ai", false, true, "Thử nghiệm nội bộ", ""),

            new FeatureEntry("TAX-001", "Tính VAT xuôi / ngược", "tinh vat gtgt thue gia tri gia tang xuoi nguoc tach thue",
                    "Thuế & MST → Tính VAT xuôi / ngược", "/tax", false, true, "Sẵn sàng", ""),
            new FeatureEntry("TAX-002", "Tính đơn giá & làm tròn", "tinh don gia lam tron nguoc tu tong tien",
                    "Thuế & MST → Tính đơn giá & làm tròn", "/tax?tool=unit", false, true, "Sẵn sàng", ""),
            new FeatureEntry("TAX-003", "VAT chênh & TNDN", "vat chenh tndn thue thu nhap doanh nghiep goi dich vu",
                    "Thuế & MST → VAT chênh & TNDN", "/tax?tool=cit", false, true, "Sẵn sàng", ""),
            new FeatureEntry("TAX-004", "Tra cứu MST", "tra cuu mst ma so thue doanh nghiep hang loat ca nhan tncn vietqr",
                    "Thuế & MST → Tra cứu MST", "/tax?tool=mst", false, true, "Sẵn sàng (DN trực tuyến & hàng loạt; cá nhân chờ nguồn tích hợp)", ""),
            new FeatureEntry("TAX-005", "Tra cơ quan BHXH", "tra co quan bhxh bao hiem xa hoi ma cq dia ban phuong xa tinh",
                    "Thuế & MST → Tra cơ quan BHXH", "/tax?tool=bhxh", false, true, "Sẵn sàng", ""),
            new FeatureEntry("TAX-006", "Nhập danh mục BHXH từ CSV", "nhap danh muc bhxh csv tsv import cap nhat dia ban",
                    "Thuế & MST → Nhập danh mục BHXH", "/tax?tool=csv", true, true, "Chỉ dành cho Admin", ""),

            new FeatureEntry("DOC-001", "Điền mẫu Word tự động & OCR", "dien mau word docx phieu bieu mau tu dong ocr dkkd cccd",
                    "Phiếu & Hợp đồng → Điền mẫu Word tự động", "/documents", false, true, "Sẵn sàng", ""),
            new FeatureEntry("DOC-002", "Nhập mẫu Word", "nhap mau word upload mau bieu docx quan ly template",
                    "Phiếu & Hợp đồng → Nhập mẫu Word", "/documents?tool=import", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("DOC-005", "Lập hợp đồng & bảng giá", "lap hop dong bang gia dich vu xuat docx in hop dong",
                    "Phiếu & Hợp đồng → Lập hợp đồng & bảng giá", "/documents?category=CONTRACT", false, true, "Sẵn sàng", ""),

            new FeatureEntry("INV-004", "Album mẫu hóa đơn & báo giá", "mau hoa don album hoa don bao gia hoa don nha cung cap misa",
                    "Hóa đơn → Album mẫu hóa đơn và báo giá", "/einvoice", false, true, "Sẵn sàng", ""),
            new FeatureEntry("INV-001", "Tra cứu TK01-MS", "tra cuu tk01 ms to khai dang ky hoa don dien tu",
                    "Hóa đơn → Tra cứu TK01-MS", "/einvoice", false, false, "Chưa triển khai: đang chờ API đối tác hóa đơn điện tử (MS-Invoice).", ""),
            new FeatureEntry("INV-002", "Quản lý & phát hành hóa đơn điện tử", "xuat hoa don dien tu phat hanh hoa don tra cuu hoa don da phat hanh",
                    "Hóa đơn điện tử", "/einvoice", false, false, "Chưa triển khai: đang chờ kết nối API nhà cung cấp hóa đơn điện tử.", ""),
            new FeatureEntry("INV-003", "Tải hàng loạt PDF / XML hóa đơn", "tai hang loat pdf xml hoa don dien tu theo ky",
                    "Hóa đơn → Tải hàng loạt PDF / XML", "/einvoice", false, false, "Chưa triển khai: đang chờ API đối tác hóa đơn điện tử (MS-Invoice).", ""),

            new FeatureEntry("SIGN-003", "Bộ 5 công cụ PDF", "pdf gop pdf merge cat tach pdf sang png anh sang pdf nen pdf word sang pdf",
                    "Ký số & PDF → Bộ 5 công cụ PDF", "/signing", false, true, "Sẵn sàng (xử lý tại trình duyệt)", ""),
            new FeatureEntry("SIGN-001", "Ký số từ xa (Link TTL)", "ky so tu xa link ttl smartca mysign esign ky dien tu tu xa",
                    "Ký số & PDF → Ký số từ xa", "/signing", false, false, "Chưa triển khai: đang chờ tài liệu API và sandbox từ nhà cung cấp ký số.", ""),
            new FeatureEntry("SIGN-002", "Ký số USB Token", "ky so usb token ky truc tiep chung thu so pkcs11",
                    "Ký số & PDF → Ký số USB Token", "/signing", false, false, "Chưa triển khai: cần agent ký số cục bộ và thiết bị USB Token thực tế.", ""),

            new FeatureEntry("LIB-001", "Kho phần mềm và tài liệu", "kho phan mem kho chung tai lieu bo cai driver token itaxviewer etax",
                    "Kho tài liệu → Kho phần mềm và tài liệu", "/library", false, true, "Sẵn sàng", ""),
            new FeatureEntry("LIB-002", "Tải tệp lên kho chung", "tai tep len upload file thu muc kho chung",
                    "Kho tài liệu → Tải tệp lên", "/library?tool=upload", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("LIB-003", "Biểu mẫu ngân hàng", "bieu mau ngan hang ho so nop thue dien tu",
                    "Kho tài liệu → Biểu mẫu ngân hàng", "/library?tool=bank", false, true, "Sẵn sàng", ""),
            new FeatureEntry("LIB-004", "Tài liệu nội bộ", "tai lieu noi bo tep noi bo han che quyen",
                    "Kho tài liệu → Tài liệu nội bộ", "/library?tool=internal", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("LIB-005", "Bài viết hướng dẫn", "bai viet huong dan so tay markdown ky thuat",
                    "Kho tài liệu → Hướng dẫn", "/library?tool=guides", false, true, "Sẵn sàng", ""),
            new FeatureEntry("LIB-006", "Tệp của tôi (Kho cá nhân)", "tep cua toi kho ca nhan ban nhap thung rac dung luong",
                    "Kho tài liệu → Tệp của tôi", "/library?tool=personal", false, true, "Sẵn sàng", ""),

            new FeatureEntry("ADM-001", "Quản lý người dùng", "quan ly nguoi dung tao tai khoan phan quyen khoa tai khoan",
                    "Quản trị → Người dùng", "/admin", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("ADM-003", "Tra cứu nhật ký hoạt động", "tra cuu nhat ky hoat dong audit log lich su thao tac",
                    "Quản trị → Nhật ký", "/admin?tab=audit", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("ADM-005", "Cấu hình dùng chung", "cau hinh dung chung vat mac dinh bang gia phap nhan ben a",
                    "Quản trị → Cấu hình", "/admin?tab=config", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("LIB-008", "Quản trị hạn mức dung lượng", "quan tri han muc dung luong kho ca nhan quota gb gib",
                    "Quản trị → Lưu trữ", "/admin?tab=storage", true, true, "Chỉ dành cho Admin", ""),
            new FeatureEntry("AI-ADM", "Quản trị Trợ lý AI & RAG", "quan tri ai nguon tri thuc rag han muc luot hoi token gateway",
                    "Quản trị → Trợ lý AI", "/admin?tab=ai", true, true, "Chỉ dành cho Admin", ""),

            new FeatureEntry("EXT-CRM", "Quản lý khách hàng (CRM)", "crm quan ly khach hang ho so khach hang cham soc khach hang",
                    "Ngoài phạm vi AccOffice", "", false, false, "Chưa triển khai: CRM nằm ngoài phạm vi hệ thống AccOffice hiện tại.", ""),
            new FeatureEntry("EXT-LEDGER", "Sổ sách kế toán & BCTC", "so sach ke toan bao cao tai chinh bctc quyet toan thue hach toan chung tu",
                    "Ngoài phạm vi AccOffice", "", false, false, "Chưa triển khai: AccOffice là công cụ hỗ trợ nghiệp vụ văn phòng kế toán, chưa có phân hệ hạch toán sổ sách/BCTC.", ""),
            new FeatureEntry("EXT-INV-OCR", "OCR đọc hóa đơn đầu vào", "ocr hoa don doc anh hoa don xml tu anh",
                    "Ngoài phạm vi hiện tại", "", false, false, "Chưa triển khai: hiện chỉ hỗ trợ AI OCR giấy ĐKKD và CCCD trong mục Phiếu & Hợp đồng.", "")
    );

    private AccOfficeCatalog() {}

    static boolean hasLikelyMatch(String query) {
        var matches = search(query, 3);
        return !matches.isEmpty() && matches.get(0).score() >= 35;
    }

    static Optional<FeatureEntry> byCode(String code) {
        return ENTRIES.stream().filter(e -> e.code().equalsIgnoreCase(code)).findFirst();
    }

    static List<Match> search(String query, int limit) {
        String folded = AiKnowledgeService.fold(query);
        if (folded.isBlank()) return List.of();
        List<String> tokens = Arrays.stream(folded.split("\\s+"))
                .filter(t -> t.length() >= 2 && !STOP_TOKENS.contains(t))
                .distinct()
                .toList();
        if (tokens.isEmpty()) return List.of();

        String normalizedQuery = " " + String.join(" ", tokens) + " ";
        var scored = new ArrayList<Match>();
        for (FeatureEntry entry : ENTRIES) {
            int score = score(entry, folded, normalizedQuery, tokens);
            if (score > 0) scored.add(new Match(entry, score));
        }
        scored.sort(Comparator.comparingInt(Match::score).reversed().thenComparing(m -> m.entry().code()));
        return scored.size() > limit ? scored.subList(0, limit) : scored;
    }

    private static int score(FeatureEntry entry, String fullFolded, String cleanQuery, List<String> tokens) {
        String code = AiKnowledgeService.fold(entry.code());
        if (fullFolded.contains(code)) return 120;

        String name = AiKnowledgeService.fold(entry.name());
        String syn = AiKnowledgeService.fold(entry.synonyms());
        String haystack = " " + name + " " + syn + " ";

        int s = 0;
        if (fullFolded.contains(name)) s += 95;
        String cleanTrim = cleanQuery.strip();
        if (cleanTrim.length() >= 4 && haystack.contains(" " + cleanTrim + " ")) {
            s += 80;
        }

        int matched = 0;
        int nameMatched = 0;
        for (String tok : tokens) {
            if (haystack.contains(" " + tok + " ")) {
                matched++;
                if ((" " + name + " ").contains(" " + tok + " ")) nameMatched++;
            } else if (tok.length() >= 4 && haystack.contains(tok)) {
                matched++;
            }
        }
        if (matched == 0) return s;

        int coverage = (matched * 55) / tokens.size();
        s += coverage + matched * 8 + nameMatched * 10;
        // Require at least 2 meaningful tokens when the user gave >= 3 tokens unless exact phrase/code matched.
        if (tokens.size() >= 3 && matched < 2 && s < 75) return 0;
        return s >= 30 ? s : 0;
    }

    /**
     * Resolve user selection ("1", "2"...) from a prior disambiguation reply.
     */
    static Optional<FeatureEntry> resolveChoice(String replyText, String previousAssistantMessage) {
        if (replyText == null || previousAssistantMessage == null) return Optional.empty();
        String trimmed = replyText.strip();
        if (!trimmed.matches("[1-5]")) return Optional.empty();
        int chosen = Integer.parseInt(trimmed);
        for (String line : previousAssistantMessage.split("\\R")) {
            Matcher m = CHOICE_LINE.matcher(line);
            if (m.find() && Integer.parseInt(m.group(1)) == chosen) {
                return byCode(m.group(2));
            }
        }
        return Optional.empty();
    }

    static String renderSingle(FeatureEntry entry, boolean isAdmin, List<AiKnowledgeService.SearchResult> guideRefs) {
        if (entry.adminOnly() && !isAdmin) {
            return "Chức năng bạn hỏi thuộc quyền **Quản trị viên (Admin)**, tài khoản hiện tại của bạn không có quyền truy cập nên hệ thống không hiển thị đường dẫn hoặc dữ liệu liên quan.";
        }
        if (!entry.implemented()) {
            return "**" + entry.name() + "** (`" + entry.code() + "`) hiện **chưa được triển khai** trong AccOffice.\n"
                    + "- Tình trạng: " + entry.statusNote() + "\n"
                    + "- Hệ thống không tạo đường dẫn cho chức năng chưa sẵn sàng.";
        }
        StringBuilder out = new StringBuilder();
        out.append("**").append(entry.name()).append("** (`").append(entry.code()).append("`)\n")
                .append("- Vị trí trên menu: **").append(entry.menuLocation()).append("**\n")
                .append("- Tình trạng: ").append(entry.statusNote()).append("\n\n")
                .append("[Mở ").append(entry.name()).append("](").append(entry.path()).append(")");
        if (guideRefs != null && !guideRefs.isEmpty()) {
            out.append("\n\nHướng dẫn nội bộ liên quan: **").append(guideRefs.get(0).title()).append("** [1] (bấm nguồn tham khảo bên dưới để mở bài).");
        }
        return out.toString();
    }

    public static String renderMatches(String query, boolean isAdmin, List<AiKnowledgeService.SearchResult> guideRefs) {
        List<Match> raw = search(query, 5);
        if (raw.isEmpty()) {
            return "Mình chưa tìm thấy chức năng khớp rõ trong danh mục AccOffice cho yêu cầu này. "
                    + "Bạn có thể nêu tên màn hình, mã chức năng (ví dụ `TAX-004`, `INV-004`) hoặc mô tả cụ thể hơn việc cần làm nhé.";
        }

        // Check permission-first: if top matches are admin-only and user is not admin, do not leak admin paths.
        List<Match> accessible = raw.stream()
                .filter(m -> !m.entry().adminOnly() || isAdmin)
                .toList();
        if (accessible.isEmpty()) {
            return "Chức năng phù hợp với yêu cầu của bạn thuộc quyền **Quản trị viên (Admin)**. "
                    + "Tài khoản hiện tại không có quyền truy cập nên hệ thống không hiển thị đường dẫn.";
        }

        Match top = accessible.get(0);
        if (!isAdmin && raw.get(0).entry().adminOnly() && raw.get(0).score() >= top.score() + 10) {
            return "Chức năng bạn hỏi thuộc quyền **Quản trị viên (Admin)**, tài khoản hiện tại của bạn không có quyền truy cập nên hệ thống không hiển thị đường dẫn.";
        }
        if (accessible.size() == 1 || top.score() >= accessible.get(1).score() + 25) {
            return renderSingle(top.entry(), isAdmin, guideRefs);
        }

        StringBuilder sb = new StringBuilder("Có nhiều chức năng phù hợp, bạn muốn mở hoặc xem mục nào? (Trả lời số thứ tự `1`, `2`… hoặc gõ rõ tên chức năng)\n");
        int limit = Math.min(4, accessible.size());
        for (int i = 0; i < limit; i++) {
            FeatureEntry e = accessible.get(i).entry();
            sb.append(i + 1).append(". **").append(e.code()).append("** · ").append(e.name())
                    .append(" — *").append(e.implemented() ? e.statusNote() : "Chưa triển khai").append("*\n");
        }
        return sb.toString().strip();
    }
}
