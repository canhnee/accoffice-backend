package com.accoffice.common.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "Dữ liệu đầu vào không hợp lệ"),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "Chưa xác thực hoặc phiên đã hết hạn"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Không tìm thấy dữ liệu"),
    CONFLICT(HttpStatus.CONFLICT, "Dữ liệu đã tồn tại"),
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "Thử quá nhiều lần, vui lòng đợi"),
    AI_DISABLED(HttpStatus.FORBIDDEN, "Tính năng AI đang bị tắt"),
    CHAT_LIMIT_REACHED(HttpStatus.TOO_MANY_REQUESTS, "Đã dùng hết hạn mức chat hôm nay"),
    OCR_LIMIT_REACHED(HttpStatus.TOO_MANY_REQUESTS, "Đã dùng hết hạn mức OCR hôm nay"),
    CHAT_TOKEN_LIMIT_REACHED(HttpStatus.TOO_MANY_REQUESTS, "Đã dùng hết ngân sách token chat hôm nay"),
    QUOTA_VERSION_CONFLICT(HttpStatus.CONFLICT, "Chính sách hạn mức đã thay đổi"),
    EXTERNAL_ERROR(HttpStatus.BAD_GATEWAY, "Lỗi kết nối dịch vụ bên ngoài"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Lỗi hệ thống nội bộ");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getDefaultMessage() {
        return defaultMessage;
    }
}
