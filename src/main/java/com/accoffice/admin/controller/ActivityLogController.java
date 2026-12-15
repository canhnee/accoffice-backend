package com.accoffice.admin.controller;

import com.accoffice.admin.model.ActivityLog;
import com.accoffice.admin.repository.ActivityLogRepository;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.response.PageResponse;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/activity")
public class ActivityLogController {

    private final ActivityLogRepository repository;

    public ActivityLogController(ActivityLogRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public ApiResponse<PageResponse<ActivityLog>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return ApiResponse.success(PageResponse.from(repository.findAllByOrderByTsDesc(PageRequest.of(page, size))));
    }
}
