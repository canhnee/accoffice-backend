package com.accoffice.storage.controller;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.PersonalStorageService;
import com.accoffice.storage.model.StorageEvent;
import com.accoffice.storage.model.StorageQuota;
import com.accoffice.storage.repository.StorageEventRepository;
import com.accoffice.storage.repository.StorageQuotaRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/storage")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminStorageController {

    public record UserQuotaSummary(Long userId, String username, String fullName, boolean active,
                                   long quotaBytes, long usedBytes, long reservedBytes, long remainingBytes, long fileCount) {}
    public record AdminStorageOverview(long defaultQuotaBytes, long totalQuotaBytes, long totalUsedBytes,
                                       long totalReservedBytes, List<UserQuotaSummary> users) {}
    public record UpdateQuotaRequest(@NotNull @Min(0) Long quotaBytes) {}

    private final PersonalStorageService personal;
    private final StorageQuotaRepository quotas;
    private final StorageEventRepository events;
    private final JdbcClient db;
    private final ApplicationEventPublisher activityEvents;

    @GetMapping
    public ApiResponse<AdminStorageOverview> overview() {
        long def = personal.getDefaultQuotaBytes();
        List<UserQuotaSummary> list = db.sql("""
                SELECT u.id, u.username, u.full_name, u.active,
                       COALESCE(q.quota_bytes, ?) AS quota_bytes,
                       COALESCE(q.used_bytes, 0) AS used_bytes,
                       COALESCE(q.reserved_bytes, 0) AS reserved_bytes,
                       (SELECT COUNT(*) FROM files f WHERE f.owner_id = u.id AND f.scope = 'PERSONAL'
                          AND f.status IN ('READY', 'TEMPORARY', 'TRASH')) AS file_count
                FROM users u
                LEFT JOIN storage_quotas q ON q.user_id = u.id
                ORDER BY u.username ASC
                """).param(def).query((rs, rowNum) -> {
            long qb = rs.getLong("quota_bytes");
            long ub = rs.getLong("used_bytes");
            long rb = rs.getLong("reserved_bytes");
            return new UserQuotaSummary(
                    rs.getLong("id"), rs.getString("username"), rs.getString("full_name"), rs.getBoolean("active"),
                    qb, ub, rb, Math.max(0L, qb - ub - rb), rs.getLong("file_count")
            );
        }).list();

        long totQ = list.stream().mapToLong(UserQuotaSummary::quotaBytes).sum();
        long totU = list.stream().mapToLong(UserQuotaSummary::usedBytes).sum();
        long totR = list.stream().mapToLong(UserQuotaSummary::reservedBytes).sum();
        return ApiResponse.success(new AdminStorageOverview(def, totQ, totU, totR, list));
    }

    @PutMapping("/default-quota")
    @Transactional
    public ApiResponse<Map<String, Long>> updateDefaultQuota(
            @Valid @RequestBody UpdateQuotaRequest req,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        db.sql("""
                INSERT INTO system_settings(setting_key, value_json, updated_by, updated_at)
                VALUES ('default_storage_quota_bytes', ?::jsonb, ?, now())
                ON CONFLICT (setting_key) DO UPDATE
                SET value_json = EXCLUDED.value_json, updated_by = EXCLUDED.updated_by, updated_at = now()
                """).param(String.valueOf(req.quotaBytes())).param(actor.id()).update();
        activityEvents.publishEvent(new ActivityEvent(actor.id(), "Cập nhật hạn mức mặc định",
                req.quotaBytes() + " bytes", http.getRemoteAddr()));
        return ApiResponse.success(Map.of("defaultQuotaBytes", req.quotaBytes()));
    }

    @PutMapping("/{userId}/quota")
    @Transactional
    public ApiResponse<StorageQuota> updateUserQuota(
            @PathVariable Long userId,
            @Valid @RequestBody UpdateQuotaRequest req,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        Boolean exists = db.sql("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?)").param(userId).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(exists)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy người dùng.");
        }
        StorageQuota q = personal.ensureQuotaLocked(userId);
        q.setQuotaBytes(req.quotaBytes());
        q.setUpdatedAt(OffsetDateTime.now());
        quotas.saveAndFlush(q);
        personal.recordEvent(null, actor.id(), "ADMIN_UPDATE_QUOTA",
                Map.of("targetUserId", userId, "quotaBytes", req.quotaBytes()));
        activityEvents.publishEvent(new ActivityEvent(actor.id(), "Cấp hạn mức lưu trữ",
                "userId=" + userId + " -> " + req.quotaBytes() + " bytes", http.getRemoteAddr()));
        return ApiResponse.success(q);
    }

    @GetMapping("/events")
    public ApiResponse<List<StorageEvent>> listEvents() {
        return ApiResponse.success(events.findTop100ByOrderByCreatedAtDescIdDesc());
    }

    /**
     * Support-access workflow requires PO approval mechanism not yet enabled; deny & audit per SRS-LIB-Personal.
     */
    @PostMapping("/support-access/{targetUserId}")
    public ApiResponse<Void> requestSupportAccess(
            @PathVariable Long targetUserId,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        personal.recordEvent(null, actor.id(), "SUPPORT_ACCESS_DENIED",
                Map.of("targetUserId", targetUserId, "reason", "Quy trình phê duyệt truy cập hỗ trợ chưa được bật"));
        activityEvents.publishEvent(new ActivityEvent(actor.id(), "Từ chối truy cập hỗ trợ kho riêng",
                "targetUserId=" + targetUserId, http.getRemoteAddr()));
        throw new BusinessException(ErrorCode.FORBIDDEN, "Chức năng truy cập hỗ trợ có phê duyệt chưa được bật.");
    }
}
