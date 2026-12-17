package com.accoffice.storage;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.model.StoredFile;
import org.springframework.stereotype.Component;

@Component
public class StorageAccessPolicy {

    public boolean isAdmin(UserPrincipal actor) {
        return actor != null && "ADMIN".equals(actor.role());
    }

    public void requireCompanyReadable(StoredFile file, UserPrincipal actor) {
        if (file == null || !file.isReady() || file.getOwnerId() != null
                || "PERSONAL".equals(file.getScope()) || !"READY".equals(file.getStatus())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp.");
        }
        if (("INTERNAL".equals(file.getScope()) || file.isInternal()) && !isAdmin(actor)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Bạn không có quyền đọc tệp nội bộ.");
        }
    }

    public void requireCompanyManageable(StoredFile file, UserPrincipal actor) {
        if (!isAdmin(actor)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Chỉ Admin được phép quản lý kho công ty.");
        }
        if (file == null || file.getOwnerId() != null || "PERSONAL".equals(file.getScope())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp trong kho công ty.");
        }
    }

    public void requirePersonalOwner(StoredFile file, UserPrincipal actor) {
        if (actor == null || file == null || !"PERSONAL".equals(file.getScope())
                || file.getOwnerId() == null || !actor.id().equals(file.getOwnerId())) {
            // SRS-LIB-Personal: return 404 for both missing and unauthorized personal files to avoid ID leaks
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp.");
        }
    }
}
