package com.accoffice.ai.export;

import com.accoffice.ai.chat.ConversationFilterTool;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Confirmation-gated, account- and conversation-isolated temporary export service.
 * Never persists files into personal or shared MinIO storage.
 * Verifies active user & ownership on preview, confirm, cancel, list, and download.
 */
@Service
public class AiExportService {
    public static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    public static final List<String> BUSINESS_COLUMNS = List.of(
            "STT", "Mã số thuế", "Tên doanh nghiệp", "Địa chỉ", "Trạng thái", "Nguồn tra cứu", "Kết quả", "Ghi chú lỗi"
    );

    private final JdbcClient db;
    private final ObjectMapper mapper;
    private final Map<String, ExportFormatter> formatters;
    private final Path tempDir;

    public record ExportSummary(
            UUID id,
            UUID conversationId,
            UUID messageId,
            String format,
            String status,
            String filename,
            String title,
            String scopeLabel,
            String filterCriteria,
            String sourceLabel,
            String lookupTimeLabel,
            int rowCount,
            int errorRowCount,
            List<String> columns,
            Long fileSize,
            String errorMessage,
            OffsetDateTime createdAt,
            OffsetDateTime confirmedAt,
            OffsetDateTime expiresAt
    ) {}

    public record DownloadPayload(Resource resource, String filename, String contentType, long size) {}

    public AiExportService(
            JdbcClient db,
            ObjectMapper mapper,
            List<ExportFormatter> formatterBeans,
            @Value("${app.ai.export-temp-dir:}") String configuredDir
    ) {
        this.db = db;
        this.mapper = mapper;
        this.formatters = formatterBeans.stream()
                .collect(Collectors.toMap(f -> f.format().toUpperCase(Locale.ROOT), Function.identity()));
        this.tempDir = (configuredDir == null || configuredDir.isBlank())
                ? Path.of(System.getProperty("java.io.tmpdir"), "accoffice-ai-exports").toAbsolutePath().normalize()
                : Path.of(configuredDir).toAbsolutePath().normalize();
    }

    public boolean supportsFormat(String format) {
        return format != null && formatters.containsKey(format.toUpperCase(Locale.ROOT));
    }

    @Transactional
    public ExportSummary createBusinessExportPreview(
            long userId,
            UUID conversationId,
            UUID messageId,
            UUID snapshotId,
            String format,
            String scopeLabel,
            String filterCriteria,
            String sourceLabel,
            OffsetDateTime lookupTime,
            List<ConversationFilterTool.BusinessRow> exportedRows,
            int errorRowCount
    ) {
        requireActiveConversationOwner(userId, conversationId);
        String fmt = format.toUpperCase(Locale.ROOT);
        ExportFormatter formatter = formatters.get(fmt);
        if (formatter == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "Hiện chưa hỗ trợ xuất định dạng " + fmt + ". Vui lòng chọn Excel (.xlsx).");
        }
        if (exportedRows == null || exportedRows.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "Không có dữ liệu hợp lệ để tạo file xuất.");
        }

        UUID id = UUID.randomUUID();
        String nowStamp = OffsetDateTime.now(VN_ZONE).format(FILE_TS_FMT);
        String filename = "accoffice-mst-" + nowStamp + formatter.extension();
        String title = "Danh sách tra cứu MST doanh nghiệp (" + scopeLabel + ")";
        String lookupLabel = (lookupTime == null
                ? OffsetDateTime.now(VN_ZONE)
                : lookupTime.atZoneSameInstant(VN_ZONE).toOffsetDateTime())
                .format(TS_FMT) + " (giờ Việt Nam)";

        List<List<String>> tableRows = new ArrayList<>(exportedRows.size());
        for (int i = 0; i < exportedRows.size(); i++) {
            var r = exportedRows.get(i);
            tableRows.add(List.of(
                    String.valueOf(i + 1),
                    r.mst() == null ? "" : r.mst(),
                    r.name() == null ? "" : r.name(),
                    r.address() == null ? "" : r.address(),
                    r.status() == null ? "" : r.status(),
                    r.source() == null ? "" : r.source(),
                    r.ok() ? "Thành công" : "Lỗi tra cứu",
                    r.error() == null ? "" : r.error()
            ));
        }

        String columnsJson;
        String payloadJson;
        try {
            columnsJson = mapper.writeValueAsString(BUSINESS_COLUMNS);
            payloadJson = mapper.writeValueAsString(tableRows);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Không chuẩn bị được dữ liệu xem trước file xuất.");
        }

        db.sql("""
                INSERT INTO ai_exports(
                    id, conversation_id, user_id, message_id, snapshot_id,
                    export_format, status, filename, title, scope_label, filter_criteria,
                    source_label, lookup_time_label, row_count, error_row_count,
                    columns_json, payload_json, created_at, expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING_CONFIRMATION', ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, clock_timestamp(), clock_timestamp() + interval '30 minutes')
                """)
                .param(id).param(conversationId).param(userId).param(messageId).param(snapshotId)
                .param(fmt).param(filename).param(title).param(scopeLabel)
                .param(filterCriteria == null ? "" : filterCriteria)
                .param(sourceLabel == null ? "VietQR" : sourceLabel)
                .param(lookupLabel)
                .param(exportedRows.size()).param(Math.max(0, errorRowCount))
                .param(columnsJson).param(payloadJson)
                .update();

        return getSummaryForOwner(userId, id);
    }

    public List<ExportSummary> listByConversation(long userId, UUID conversationId) {
        requireActiveConversationOwner(userId, conversationId);
        return db.sql("""
                SELECT id, conversation_id, message_id, export_format, status, filename, title,
                       scope_label, filter_criteria, source_label, lookup_time_label,
                       row_count, error_row_count, columns_json::text AS cols_text,
                       file_size, error_message, created_at, confirmed_at, expires_at
                FROM ai_exports
                WHERE conversation_id=? AND user_id=?
                ORDER BY created_at ASC
                """)
                .param(conversationId).param(userId)
                .query(this::mapSummary)
                .list();
    }

    private record ConfirmRow(
            UUID id, String format, String status, String filename, String title,
            String scopeLabel, String filterCriteria, String sourceLabel, String lookupTimeLabel,
            int errorRowCount, String colsText, String payloadText, String storagePath, OffsetDateTime expiresAt
    ) {}

    @Transactional
    public ExportSummary confirm(long userId, UUID exportId) {
        requireActiveUser(userId);
        var rowOpt = db.sql("""
                SELECT e.id, e.conversation_id, e.export_format, e.status, e.filename, e.title,
                       e.scope_label, e.filter_criteria, e.source_label, e.lookup_time_label,
                       e.row_count, e.error_row_count, e.columns_json::text AS cols_text,
                       e.payload_json::text AS payload_text, e.storage_path, e.expires_at
                FROM ai_exports e
                JOIN ai_conversations c ON c.id = e.conversation_id AND c.deleted_at IS NULL
                WHERE e.id=? AND e.user_id=?
                FOR UPDATE OF e
                """)
                .param(exportId).param(userId)
                .query((rs, n) -> new ConfirmRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("export_format"),
                        rs.getString("status"),
                        rs.getString("filename"),
                        rs.getString("title"),
                        rs.getString("scope_label"),
                        rs.getString("filter_criteria"),
                        rs.getString("source_label"),
                        rs.getString("lookup_time_label"),
                        rs.getInt("error_row_count"),
                        rs.getString("cols_text"),
                        rs.getString("payload_text"),
                        Optional.ofNullable(rs.getString("storage_path")).orElse(""),
                        rs.getObject("expires_at", OffsetDateTime.class)
                )).optional();

        if (rowOpt.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy yêu cầu xuất file.");
        }
        ConfirmRow row = rowOpt.get();
        String status = row.status();
        OffsetDateTime expiresAt = row.expiresAt();
        OffsetDateTime now = OffsetDateTime.now();

        if (expiresAt.isBefore(now) && ("PENDING_CONFIRMATION".equals(status) || "READY".equals(status))) {
            deleteTempFileQuietly(row.storagePath());
            db.sql("UPDATE ai_exports SET status='EXPIRED', storage_path=NULL WHERE id=?").param(exportId).update();
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Yêu cầu xuất file đã hết hạn. Vui lòng tạo lại yêu cầu xuất mới.");
        }

        // Idempotent: repeated confirm clicks return the existing READY file without duplicating.
        if ("READY".equals(status)) {
            return getSummaryForOwner(userId, exportId);
        }
        if ("CANCELLED".equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Yêu cầu xuất file này đã bị hủy trước đó.");
        }
        if ("EXPIRED".equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Yêu cầu xuất file đã hết hạn.");
        }

        String fmt = row.format();
        ExportFormatter formatter = formatters.get(fmt.toUpperCase(Locale.ROOT));
        if (formatter == null) {
            db.sql("UPDATE ai_exports SET status='FAILED', error_message=? WHERE id=?")
                    .param("Định dạng xuất chưa được hỗ trợ: " + fmt).param(exportId).update();
            return getSummaryForOwner(userId, exportId);
        }

        db.sql("UPDATE ai_exports SET status='GENERATING', confirmed_at=COALESCE(confirmed_at, clock_timestamp()) WHERE id=?")
                .param(exportId).update();

        try {
            List<String> columns = mapper.readValue(row.colsText(), new TypeReference<>() {});
            List<List<String>> rows = mapper.readValue(row.payloadText(), new TypeReference<>() {});
            String exportedAt = OffsetDateTime.now(VN_ZONE).format(TS_FMT) + " (giờ Việt Nam)";
            byte[] bytes = formatter.render(new ExportFormatter.ExportData(
                    row.title(),
                    row.scopeLabel(),
                    row.filterCriteria(),
                    row.sourceLabel(),
                    row.lookupTimeLabel(),
                    exportedAt,
                    columns,
                    rows,
                    row.errorRowCount()
            ));
            if (bytes == null || bytes.length == 0) {
                throw new IOException("Nội dung file xuất rỗng.");
            }
            Files.createDirectories(tempDir);
            Path target = tempDir.resolve(exportId + formatter.extension()).normalize();
            if (!target.startsWith(tempDir)) {
                throw new SecurityException("Đường dẫn file tạm không hợp lệ.");
            }
            Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            if (!Files.exists(target) || Files.size(target) == 0) {
                throw new IOException("Không xác minh được file tạm sau khi ghi.");
            }

            db.sql("""
                    UPDATE ai_exports
                    SET status='READY',
                        storage_path=?,
                        file_size=?,
                        content_type=?,
                        error_message=NULL,
                        expires_at=clock_timestamp() + interval '1 hour'
                    WHERE id=?
                    """)
                    .param(target.toString())
                    .param((long) bytes.length)
                    .param(formatter.contentType())
                    .param(exportId)
                    .update();
        } catch (Exception ex) {
            db.sql("UPDATE ai_exports SET status='FAILED', error_message=?, storage_path=NULL WHERE id=?")
                    .param("Không thể tạo file xuất: " + safeErrorMessage(ex))
                    .param(exportId)
                    .update();
        }
        return getSummaryForOwner(userId, exportId);
    }

    @Transactional
    public ExportSummary cancel(long userId, UUID exportId) {
        requireActiveUser(userId);
        var rowOpt = db.sql("""
                SELECT e.status, e.storage_path
                FROM ai_exports e
                JOIN ai_conversations c ON c.id = e.conversation_id AND c.deleted_at IS NULL
                WHERE e.id=? AND e.user_id=?
                FOR UPDATE OF e
                """)
                .param(exportId).param(userId)
                .query((rs, n) -> new String[]{rs.getString("status"), Optional.ofNullable(rs.getString("storage_path")).orElse("")})
                .optional();
        if (rowOpt.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy yêu cầu xuất file.");
        }
        String status = rowOpt.get()[0];
        if ("READY".equals(status) || "GENERATING".equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Không thể hủy khi file đã được tạo hoặc đang được tạo.");
        }
        if ("PENDING_CONFIRMATION".equals(status)) {
            deleteTempFileQuietly(rowOpt.get()[1]);
            db.sql("UPDATE ai_exports SET status='CANCELLED', storage_path=NULL WHERE id=?").param(exportId).update();
        }
        return getSummaryForOwner(userId, exportId);
    }

    public DownloadPayload download(long userId, UUID exportId) {
        // Re-verify active user on every download attempt.
        requireActiveUser(userId);
        var rowOpt = db.sql("""
                SELECT e.status, e.filename, e.content_type, e.storage_path, e.expires_at
                FROM ai_exports e
                JOIN ai_conversations c ON c.id = e.conversation_id AND c.deleted_at IS NULL
                WHERE e.id=? AND e.user_id=?
                """)
                .param(exportId).param(userId)
                .query((rs, n) -> new Object[]{
                        rs.getString("status"),
                        rs.getString("filename"),
                        rs.getString("content_type"),
                        rs.getString("storage_path"),
                        rs.getObject("expires_at", OffsetDateTime.class)
                }).optional();
        if (rowOpt.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy file xuất hoặc bạn không có quyền tải.");
        }
        Object[] row = rowOpt.get();
        String status = (String) row[0];
        String filename = (String) row[1];
        String contentType = (String) row[2];
        String storagePath = (String) row[3];
        OffsetDateTime expiresAt = (OffsetDateTime) row[4];

        if (!"READY".equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "File xuất chưa sẵn sàng để tải xuống.");
        }
        if (expiresAt.isBefore(OffsetDateTime.now())) {
            deleteTempFileQuietly(storagePath);
            db.sql("UPDATE ai_exports SET status='EXPIRED', storage_path=NULL WHERE id=?").param(exportId).update();
            throw new BusinessException(ErrorCode.INVALID_INPUT, "File xuất đã hết hạn. Vui lòng tạo lại yêu cầu mới.");
        }
        if (storagePath == null || storagePath.isBlank()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "File tạm không còn tồn tại trên máy chủ.");
        }
        Path path = Path.of(storagePath).toAbsolutePath().normalize();
        if (!path.startsWith(tempDir) || !Files.exists(path)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "File tạm không còn tồn tại hoặc đã bị dọn dẹp.");
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            return new DownloadPayload(
                    new ByteArrayResource(bytes),
                    filename,
                    contentType == null ? XlsxExportFormatter.CONTENT_TYPE : contentType,
                    bytes.length
            );
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Không thể đọc file xuất để tải xuống.");
        }
    }

    @Scheduled(fixedDelay = 15 * 60 * 1000L, initialDelay = 60 * 1000L)
    public void cleanupExpired() {
        var expired = db.sql("""
                SELECT id, storage_path FROM ai_exports
                WHERE status IN ('PENDING_CONFIRMATION', 'READY')
                  AND expires_at < clock_timestamp()
                LIMIT 200
                """).query((rs, n) -> new Object[]{
                        rs.getObject("id", UUID.class),
                        rs.getString("storage_path")
                }).list();
        for (Object[] item : expired) {
            UUID id = (UUID) item[0];
            String storagePath = (String) item[1];
            deleteTempFileQuietly(storagePath);
            db.sql("UPDATE ai_exports SET status='EXPIRED', storage_path=NULL WHERE id=?").param(id).update();
        }
    }

    private ExportSummary getSummaryForOwner(long userId, UUID exportId) {
        return db.sql("""
                SELECT id, conversation_id, message_id, export_format, status, filename, title,
                       scope_label, filter_criteria, source_label, lookup_time_label,
                       row_count, error_row_count, columns_json::text AS cols_text,
                       file_size, error_message, created_at, confirmed_at, expires_at
                FROM ai_exports
                WHERE id=? AND user_id=?
                """)
                .param(exportId).param(userId)
                .query(this::mapSummary)
                .single();
    }

    private ExportSummary mapSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        List<String> cols;
        try {
            cols = mapper.readValue(rs.getString("cols_text"), new TypeReference<>() {});
        } catch (Exception ex) {
            cols = BUSINESS_COLUMNS;
        }
        Long size = rs.getObject("file_size") == null ? null : rs.getLong("file_size");
        return new ExportSummary(
                rs.getObject("id", UUID.class),
                rs.getObject("conversation_id", UUID.class),
                rs.getObject("message_id", UUID.class),
                rs.getString("export_format"),
                rs.getString("status"),
                rs.getString("filename"),
                rs.getString("title"),
                rs.getString("scope_label"),
                rs.getString("filter_criteria"),
                rs.getString("source_label"),
                rs.getString("lookup_time_label"),
                rs.getInt("row_count"),
                rs.getInt("error_row_count"),
                cols,
                size,
                rs.getString("error_message"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("confirmed_at", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class)
        );
    }

    private void requireActiveUser(long userId) {
        boolean active = db.sql("SELECT active FROM users WHERE id=?")
                .param(userId).query(Boolean.class).optional().orElse(false);
        if (!active) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Tài khoản không còn quyền truy cập chức năng này.");
        }
    }

    private void requireActiveConversationOwner(long userId, UUID conversationId) {
        requireActiveUser(userId);
        boolean ok = db.sql("SELECT EXISTS(SELECT 1 FROM ai_conversations WHERE id=? AND user_id=? AND deleted_at IS NULL)")
                .param(conversationId).param(userId).query(Boolean.class).single();
        if (!ok) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy cuộc trò chuyện.");
        }
    }

    private void deleteTempFileQuietly(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) return;
        try {
            Path p = Path.of(pathStr).toAbsolutePath().normalize();
            if (p.startsWith(tempDir)) Files.deleteIfExists(p);
        } catch (Exception ignored) { /* Best-effort cleanup */ }
    }

    private static String safeErrorMessage(Exception ex) {
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) return "Lỗi xử lý nội bộ";
        return msg.length() > 160 ? msg.substring(0, 160) : msg;
    }
}
