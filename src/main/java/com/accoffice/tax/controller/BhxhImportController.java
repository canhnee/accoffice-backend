package com.accoffice.tax.controller;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/bhxh")
public class BhxhImportController {
    private static final List<String> HEADER = List.of("ma_tinh", "ten_tinh", "ma_xa", "ten_xa", "ma_cq", "ten_cq");
    private static final int[] LIMIT = {20, 120, 20, 150, 30, 200};
    private final JdbcTemplate db;
    private final ApplicationEventPublisher events;

    public record Preview(int previous, int added, int updated, int removed, int unchanged,
                          List<List<String>> sample, String revision) {}

    @PostMapping("/import")
    @Transactional
    public ApiResponse<Preview> upload(@RequestParam MultipartFile file,
            @RequestParam(defaultValue = "false") boolean replace,
            @RequestParam(required = false) String revision,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        List<List<String>> rows = parse(file);
        if (revision != null) db.execute("LOCK TABLE bhxh IN SHARE ROW EXCLUSIVE MODE");
        List<List<String>> current = db.query("""
                SELECT ma_tinh, ten_tinh, ma_xa, ten_xa, ma_cq, ten_cq FROM bhxh ORDER BY id
                """, (rs, i) -> Arrays.asList(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6)));
        Map<String, List<String>> old = new LinkedHashMap<>();
        for (var row : current) old.put(key(row), row);
        if (!replace && old.size() != current.size()) throw invalid("Danh mục cũ trùng mã xã. Hãy dùng chế độ thay thế.");
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (!replace) result.putAll(old);
        int added = 0, updated = 0;
        for (var row : rows) {
            var before = old.get(key(row));
            if (before == null) added++;
            else if (!before.equals(row)) updated++;
            result.put(key(row), row);
        }
        validateNames(result.values());
        int removed = current.size() + added - result.size();
        String digest = fingerprint(current, rows, replace);
        Preview summary = new Preview(current.size(), added, updated, removed, rows.size() - added - updated,
                rows.stream().limit(5).toList(), digest);
        if (revision == null) return ApiResponse.success(summary);
        if (!digest.equals(revision)) throw new BusinessException(ErrorCode.CONFLICT,
                "Tệp hoặc danh mục đã thay đổi. Hãy xem trước lại.");
        // Keep IDs of unaffected communes on incremental imports.
        if (replace) {
            db.update("DELETE FROM bhxh");
        } else {
            var changes = rows.stream().filter(row -> !row.equals(old.get(key(row)))).toList();
            db.batchUpdate("UPDATE bhxh SET ten_tinh=?, ten_xa=?, ma_cq=?, ten_cq=? WHERE ma_tinh=? AND ma_xa=?",
                    changes.stream().filter(row -> old.containsKey(key(row))).toList(), 500, (ps, row) -> {
                        ps.setString(1, row.get(1));
                        ps.setString(2, row.get(3));
                        ps.setString(3, row.get(4));
                        ps.setString(4, row.get(5));
                        ps.setString(5, row.get(0));
                        ps.setString(6, row.get(2));
                    });
            result.keySet().removeAll(old.keySet());
        }
        db.batchUpdate("INSERT INTO bhxh(ma_tinh,ten_tinh,ma_xa,ten_xa,ma_cq,ten_cq) VALUES (?,?,?,?,?,?)",
                result.values(), 500, (ps, row) -> {
                    for (int i = 0; i < row.size(); i++) ps.setString(i + 1, row.get(i));
                });
        events.publishEvent(new ActivityEvent(actor.id(), "Nhập danh mục BHXH",
                "Thêm " + added + ", sửa " + updated + ", xóa " + removed, http.getRemoteAddr()));
        return ApiResponse.success(summary);
    }

    private static String key(List<String> row) {
        return row.get(0) + "/" + row.get(2);
    }

    private static void validateNames(Collection<List<String>> rows) {
        Map<String, String> provinces = new HashMap<>();
        Map<String, String> agencies = new HashMap<>();
        for (var row : rows) {
            if (!Objects.equals(provinces.computeIfAbsent(row.get(0), k -> row.get(1)), row.get(1)))
                throw invalid("ten_tinh không nhất quán với ma_tinh " + row.get(0));
            if (!Objects.equals(agencies.computeIfAbsent(row.get(4), k -> row.get(5)), row.get(5)))
                throw invalid("ten_cq không nhất quán với ma_cq " + row.get(4));
        }
    }

    private static String fingerprint(List<List<String>> current, List<List<String>> rows, boolean replace) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((byte) (replace ? 1 : 0));
            for (var list : List.of(current, rows)) {
                digest.update(ByteBuffer.allocate(4).putInt(list.size()).array());
                for (var row : list) for (String field : row) {
                    digest.update(Objects.toString(field, "").getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<List<String>> parse(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > 5 * 1024 * 1024) throw invalid("Tệp phải có dữ liệu và tối đa 5 MB.");
        List<List<String>> rows = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes()))
                    .toString().replaceFirst("^\uFEFF", "");
            String first = text.lines().findFirst().orElse("");
            char delimiter = first.contains("\t") ? '\t' : first.contains(";") ? ';' : ',';
            CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setTrim(true).get();
            try (CSVParser parser = CSVParser.parse(text, format)) {
                Iterator<CSVRecord> it = parser.iterator();
                if (!it.hasNext() || !it.next().toList().equals(HEADER))
                    throw invalid("Dòng 1 cần đủ cột theo thứ tự " + String.join(", ", HEADER));
                while (it.hasNext()) {
                    CSVRecord record = it.next();
                    String line = "Dòng " + record.getRecordNumber() + " ";
                    if (rows.size() >= 20000) throw invalid("Tệp vượt quá 20.000 dòng dữ liệu.");
                    if (record.size() != 6) throw invalid(line + "cần đúng 6 cột.");
                    var row = record.toList();
                    for (int i = 0; i < row.size(); i++) {
                        String value = row.get(i);
                        if (value.isBlank() || value.length() > LIMIT[i] || value.chars().anyMatch(Character::isISOControl)
                                || (i % 2 == 0 && !value.matches("[A-Za-z0-9._-]+")))
                            throw invalid(line + "cột " + HEADER.get(i) + " không hợp lệ.");
                    }
                    if (!keys.add(key(row))) throw invalid(line + "trùng ma_tinh và ma_xa " + key(row));
                    rows.add(row);
                }
            }
        } catch (IOException | UncheckedIOException e) {
            throw invalid("Kiểm tra UTF-8 và dấu ngoặc kép gần dòng " + (rows.size() + 2));
        }
        if (rows.isEmpty()) throw invalid("Thiếu dòng dữ liệu sau tiêu đề.");
        return rows;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.INVALID_INPUT, message);
    }
}
