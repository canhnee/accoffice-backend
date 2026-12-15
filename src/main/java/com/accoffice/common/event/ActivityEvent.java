package com.accoffice.common.event;

public record ActivityEvent(
        Long userId,
        String action,
        String detail,
        String ip
) {
}
