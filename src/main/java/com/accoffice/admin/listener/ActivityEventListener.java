package com.accoffice.admin.listener;

import com.accoffice.admin.model.ActivityLog;
import com.accoffice.admin.repository.ActivityLogRepository;
import com.accoffice.common.event.ActivityEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class ActivityEventListener {

    private final ActivityLogRepository repository;

    public ActivityEventListener(ActivityLogRepository repository) {
        this.repository = repository;
    }

    @EventListener
    public void onActivity(ActivityEvent event) {
        ActivityLog log = new ActivityLog();
        log.setUserId(event.userId());
        log.setAction(event.action());
        log.setDetail(event.detail());
        log.setIp(event.ip());
        repository.save(log);
    }
}
