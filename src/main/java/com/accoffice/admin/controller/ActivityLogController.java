package com.accoffice.admin.controller;

import com.accoffice.admin.model.ActivityLog;
import com.accoffice.admin.repository.ActivityLogRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.response.PageResponse;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;

@RestController
@RequestMapping("/api/admin/activity")
@RequiredArgsConstructor
public class ActivityLogController {
    private final ActivityLogRepository repository;

    @GetMapping
    public ApiResponse<PageResponse<ActivityLog>> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) Long userId, @RequestParam(required = false) String action,
            @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE
                || (from != null && to != null && from.isAfter(to))) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Kiểm tra khoảng ngày và phân trang");
        }
        var paging = PageRequest.of(page, size, Sort.by("ts", "id").descending());
        var result = repository.findAll((root, query, cb) -> {
            var filters = new ArrayList<Predicate>();
            var zone = ZoneOffset.ofHours(7);
            if (userId != null) filters.add(cb.equal(root.get("userId"), userId));
            if (action != null && !action.isBlank()) {
                filters.add(cb.like(cb.lower(root.get("action")), "%" + action.strip().toLowerCase() + "%"));
            }
            if (from != null) filters.add(cb.greaterThanOrEqualTo(root.get("ts"), from.atStartOfDay().atOffset(zone)));
            if (to != null) filters.add(cb.lessThan(root.get("ts"), to.plusDays(1).atStartOfDay().atOffset(zone)));
            return cb.and(filters.toArray(Predicate[]::new));
        }, paging);
        return ApiResponse.success(PageResponse.from(result));
    }
}
