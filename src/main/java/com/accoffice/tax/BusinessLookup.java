package com.accoffice.tax;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class BusinessLookup {
    public static final int MAX_BATCH_CODES = 100;

    private final ObjectMapper json;
    private final JdbcClient db;
    private final String personalLookupUrl;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    public BusinessLookup(ObjectMapper json) {
        this(json, null, "");
    }

    @Autowired
    public BusinessLookup(
            ObjectMapper json,
            JdbcClient db,
            @Value("${app.tax.personal-lookup-url:}") String personalLookupUrl
    ) {
        this.json = json;
        this.db = db;
        this.personalLookupUrl = personalLookupUrl == null ? "" : personalLookupUrl.strip();
    }

    public record Result(
            String mst,
            String name,
            String address,
            String status,
            String shortName,
            String internationalName,
            String disclaimer,
            String source,
            OffsetDateTime checkedAt
    ) {
        public Result(String mst, String name, String address, String status,
                      String shortName, String internationalName, String disclaimer) {
            this(mst, name, address, status, shortName, internationalName, disclaimer, "live", OffsetDateTime.now());
        }
    }

    public record BatchItem(
            String taxCode,
            boolean found,
            String name,
            String address,
            String status,
            String shortName,
            String internationalName,
            String source,
            String error,
            OffsetDateTime checkedAt
    ) {}

    public record BatchResult(
            String kind,
            int total,
            int found,
            int notFound,
            int errors,
            long elapsedMs,
            List<BatchItem> items
    ) {}

    public record PersonalLookupResult(
            String taxCode,
            boolean found,
            boolean configured,
            String name,
            String address,
            String taxOffice,
            String status,
            String source,
            String message,
            OffsetDateTime checkedAt
    ) {}

    public Result lookup(String mst) {
        return lookup(mst, null);
    }

    public Result lookup(String mst, Long userId) {
        if (mst == null || !mst.matches("[0-9]{10}(-[0-9]{3})?")) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Nhập 10 chữ số hoặc 10 chữ số kèm -xxx.");
        }
        Optional<Result> cached = findCachedBusiness(mst);
        if (cached.isPresent()) {
            return cached.get();
        }
        var request = HttpRequest.newBuilder(URI.create("https://api.vietqr.io/v2/business/" + mst))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json").GET().build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            Result result = decode(mst, response.statusCode(), response.body());
            saveCachedBusiness(result, userId);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        }
    }

    public BatchResult lookupBatch(String rawKind, List<String> rawCodes, Long userId) {
        long start = System.currentTimeMillis();
        String kind = "individual".equalsIgnoreCase(rawKind) ? "individual" : "organization";
        if (rawCodes == null || rawCodes.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Vui lòng nhập ít nhất 1 mã số thuế.");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String raw : rawCodes) {
            if (raw == null) continue;
            String cleaned = raw.strip();
            if (!cleaned.isEmpty()) {
                unique.add(cleaned);
                if (unique.size() > MAX_BATCH_CODES) {
                    throw new BusinessException(ErrorCode.INVALID_INPUT, "Tối đa " + MAX_BATCH_CODES + " mã số thuế mỗi lần tra cứu.");
                }
            }
        }
        if (unique.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Vui lòng nhập ít nhất 1 mã số thuế hợp lệ.");
        }

        List<BatchItem> items = new ArrayList<>(unique.size());
        int foundCount = 0;
        int notFoundCount = 0;
        int errorCount = 0;

        for (String code : unique) {
            if ("individual".equals(kind)) {
                if (!code.matches("([0-9]{10}|[0-9]{12})")) {
                    errorCount++;
                    items.add(new BatchItem(code, false, "", "", "", "", "", "invalid", "Mã cá nhân phải gồm 10 hoặc 12 chữ số.", OffsetDateTime.now()));
                    continue;
                }
                PersonalLookupResult personal = lookupPersonal(code, "", "", userId);
                if (personal.found()) {
                    foundCount++;
                    items.add(new BatchItem(code, true, personal.name(), personal.address(), personal.status(), "", "", personal.source(), "", personal.checkedAt()));
                } else if (personal.configured()) {
                    notFoundCount++;
                    items.add(new BatchItem(code, false, "", "", "", "", "", personal.source(), personal.message(), personal.checkedAt()));
                } else {
                    errorCount++;
                    items.add(new BatchItem(code, false, "", "", "", "", "", personal.source(), personal.message(), personal.checkedAt()));
                }
                continue;
            }

            try {
                Result res = lookup(code, userId);
                foundCount++;
                items.add(new BatchItem(
                        code,
                        true,
                        res.name(),
                        res.address(),
                        res.status(),
                        res.shortName() != null ? res.shortName() : "",
                        res.internationalName() != null ? res.internationalName() : "",
                        res.source(),
                        "",
                        res.checkedAt()
                ));
            } catch (BusinessException ex) {
                if (ex.getErrorCode() == ErrorCode.NOT_FOUND) {
                    notFoundCount++;
                } else {
                    errorCount++;
                }
                items.add(new BatchItem(code, false, "", "", "", "", "", "error", ex.getMessage(), OffsetDateTime.now()));
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        return new BatchResult(kind, unique.size(), foundCount, notFoundCount, errorCount, elapsed, items);
    }

    public PersonalLookupResult lookupPersonal(String taxCode, String fullName, String address, Long userId) {
        String code = taxCode == null ? "" : taxCode.strip();
        if (!code.matches("([0-9]{10}|[0-9]{12})")) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Mã số thuế / CCCD cá nhân phải gồm 10 hoặc 12 chữ số.");
        }

        Optional<PersonalLookupResult> cached = findCachedPersonal(code);
        if (cached.isPresent()) {
            return cached.get();
        }

        if (personalLookupUrl.isBlank()) {
            return new PersonalLookupResult(
                    code,
                    false,
                    false,
                    "",
                    "",
                    "",
                    "",
                    "unconfigured",
                    "Chưa cấu hình nguồn API tra cứu MST cá nhân tự động. Vui lòng sao chép mã và tra cứu trên cổng Cục Thuế.",
                    OffsetDateTime.now()
            );
        }

        try {
            String payload = json.writeValueAsString(java.util.Map.of(
                    "kind", "individual",
                    "taxCode", code,
                    "name", fullName == null ? "" : fullName.strip(),
                    "address", address == null ? "" : address.strip()
            ));
            var request = HttpRequest.newBuilder(URI.create(personalLookupUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                return new PersonalLookupResult(code, false, true, "", "", "", "", "live", "Nguồn tra cứu cá nhân tạm thời không phản hồi (" + response.statusCode() + ").", OffsetDateTime.now());
            }
            JsonNode root = json.readTree(response.body());
            JsonNode rows = root.path("rows");
            if (!rows.isArray() || rows.isEmpty()) {
                return new PersonalLookupResult(code, false, true, "", "", "", "", "live", "Không tìm thấy thông tin MST cá nhân.", OffsetDateTime.now());
            }
            JsonNode first = rows.get(0);
            var result = new PersonalLookupResult(
                    code,
                    true,
                    true,
                    first.path("name").asText(first.path("tenNnt").asText("")),
                    first.path("address").asText(first.path("diaChi").asText("")),
                    first.path("taxOffice").asText(first.path("coQuanThue").asText("")),
                    first.path("status").asText(first.path("trangThai").asText("")),
                    "live",
                    "",
                    OffsetDateTime.now()
            );
            saveCachedPersonal(result, userId);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PersonalLookupResult(code, false, true, "", "", "", "", "live", "Tra cứu cá nhân bị gián đoạn.", OffsetDateTime.now());
        } catch (IOException e) {
            return new PersonalLookupResult(code, false, true, "", "", "", "", "live", "Không kết nối được nguồn tra cứu MST cá nhân.", OffsetDateTime.now());
        }
    }

    Result decode(String mst, int status, byte[] body) throws IOException {
        if (status == 429) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "VietQR quá tải. Vui lòng thử lại sau.");
        if (status != 200) throw unavailable();
        JsonNode root = json.readTree(body);
        String code = root.path("code").asText();
        if ("51".equals(code)) throw new BusinessException(ErrorCode.NOT_FOUND, "VietQR chưa có kết quả cho mã này.");
        JsonNode data = root.path("data");
        if (!"00".equals(code) || !mst.equals(data.path("id").asText()) || data.path("name").asText("").isBlank()) {
            throw unavailable();
        }
        return new Result(
                mst,
                data.path("name").asText(),
                data.path("address").asText(""),
                data.path("status").asText(""),
                data.path("shortName").asText(""),
                data.path("internationalName").asText(""),
                root.at("/metadata/disclaimer").asText(""),
                "live",
                OffsetDateTime.now()
        );
    }

    private Optional<Result> findCachedBusiness(String mst) {
        if (db == null) return Optional.empty();
        try {
            return db.sql("""
                    SELECT name, data_json::text, ts
                    FROM mst_history
                    WHERE mst = ?
                      AND COALESCE(data_json->>'kind', 'organization') = 'organization'
                      AND ts >= now() - interval '24 hours'
                    ORDER BY ts DESC
                    LIMIT 1
                    """)
                    .param(mst)
                    .query((rs, rowNum) -> {
                        String name = rs.getString(1);
                        String rawJson = rs.getString(2);
                        OffsetDateTime ts = rs.getObject(3, OffsetDateTime.class);
                        try {
                            JsonNode node = json.readTree(rawJson == null ? "{}" : rawJson);
                            if (name == null || name.isBlank()) return null;
                            return new Result(
                                    mst,
                                    name,
                                    node.path("address").asText(""),
                                    node.path("status").asText(""),
                                    node.path("shortName").asText(""),
                                    node.path("internationalName").asText(""),
                                    node.path("disclaimer").asText(""),
                                    "cache",
                                    ts != null ? ts : OffsetDateTime.now()
                            );
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .optional()
                    .filter(java.util.Objects::nonNull);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private void saveCachedBusiness(Result result, Long userId) {
        if (db == null) return;
        try {
            String payload = json.writeValueAsString(java.util.Map.of(
                    "kind", "organization",
                    "address", result.address(),
                    "status", result.status(),
                    "shortName", result.shortName(),
                    "internationalName", result.internationalName(),
                    "disclaimer", result.disclaimer()
            ));
            db.sql("""
                    INSERT INTO mst_history(mst, name, data_json, user_id, ts)
                    VALUES (?, ?, CAST(? AS jsonb), ?, now())
                    """)
                    .params(result.mst(), result.name(), payload, userId)
                    .update();
        } catch (Exception ignored) {
        }
    }

    private Optional<PersonalLookupResult> findCachedPersonal(String code) {
        if (db == null) return Optional.empty();
        try {
            return db.sql("""
                    SELECT name, data_json::text, ts
                    FROM mst_history
                    WHERE mst = ?
                      AND data_json->>'kind' = 'individual'
                      AND ts >= now() - interval '24 hours'
                    ORDER BY ts DESC
                    LIMIT 1
                    """)
                    .param(code)
                    .query((rs, rowNum) -> {
                        String name = rs.getString(1);
                        String rawJson = rs.getString(2);
                        OffsetDateTime ts = rs.getObject(3, OffsetDateTime.class);
                        try {
                            JsonNode node = json.readTree(rawJson == null ? "{}" : rawJson);
                            if (name == null || name.isBlank()) return null;
                            return new PersonalLookupResult(
                                    code,
                                    true,
                                    true,
                                    name,
                                    node.path("address").asText(""),
                                    node.path("taxOffice").asText(""),
                                    node.path("status").asText(""),
                                    "cache",
                                    "",
                                    ts != null ? ts : OffsetDateTime.now()
                            );
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .optional()
                    .filter(java.util.Objects::nonNull);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private void saveCachedPersonal(PersonalLookupResult result, Long userId) {
        if (db == null) return;
        try {
            String payload = json.writeValueAsString(java.util.Map.of(
                    "kind", "individual",
                    "address", result.address(),
                    "taxOffice", result.taxOffice(),
                    "status", result.status()
            ));
            db.sql("""
                    INSERT INTO mst_history(mst, name, data_json, user_id, ts)
                    VALUES (?, ?, CAST(? AS jsonb), ?, now())
                    """)
                    .params(result.taxCode(), result.name(), payload, userId)
                    .update();
        } catch (Exception ignored) {
        }
    }

    private BusinessException unavailable() {
        return new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không đọc được dữ liệu VietQR. Vui lòng thử lại.");
    }
}
