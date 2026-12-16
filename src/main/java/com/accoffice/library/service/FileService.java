package com.accoffice.library.service;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.library.dto.request.FileLocation;
import com.accoffice.library.dto.request.PresignUploadRequest;
import com.accoffice.library.dto.response.FileItemResponse;
import com.accoffice.library.dto.response.PresignUploadResponse;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FileService {
    private final StoredFileRepository files;
    private final MinioStorageService storage;
    private final ApplicationEventPublisher events;
    private final JdbcClient db;
    private final BankDirectory banks;

    private FileItemResponse item(StoredFile f) {
        return new FileItemResponse(f.getId(), f.getSection(), f.getPrefixPath(), f.getName(),
                f.getMime(), f.getSize(), f.isInternal(), f.getCreatedAt());
    }

    public List<FileItemResponse> listBySection(String section, UserPrincipal actor) {
        return files.findBySectionAndReadyTrueOrderByPrefixPathAscNameAsc(section).stream()
                .filter(f -> !f.isInternal() || "ADMIN".equals(actor.role())).map(this::item).toList();
    }

    private void locate(StoredFile file, FileLocation input) {
        String path = input.prefixPath() == null ? "" : input.prefixPath().strip().replaceAll("^/+|/+$", "");
        String name = input.fileName().strip();
        if (name.length() > 255 || invalidPart(name) || path.length() > 300)
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tên tệp hoặc đường dẫn không hợp lệ.");
        if (!path.isEmpty()) for (String part : path.split("/")) {
            if (invalidPart(part)) throw new BusinessException(ErrorCode.INVALID_INPUT, "Kiểm tra lại tên thư mục.");
        }
        if ("bieumau".equals(file.getSection()) && !banks.names.containsKey(path))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn mã ngân hàng trong danh mục.");
        file.setPrefixPath(path);
        file.setName(name);
        file.setInternal(input.internal());
    }

    private boolean invalidPart(String part) {
        return part.isBlank() || part.equals(".") || part.equals("..") || part.contains("/")
                || part.contains("\\") || !part.equals(part.strip()) || part.chars().anyMatch(Character::isISOControl);
    }

    @Transactional
    public PresignUploadResponse createPresignedUpload(PresignUploadRequest req, UserPrincipal actor, String ip) {
        if (!List.of("phanmem", "bieumau").contains(req.section()) || req.size() > 5L * 1024 * 1024 * 1024
                || req.mime().length() > 150)
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Kiểm tra loại kho, định dạng và giới hạn 5 GiB/tệp.");
        var file = new StoredFile();
        file.setSection(req.section());
        locate(file, new FileLocation(req.prefixPath(), req.fileName(), req.internal()));
        file.setMime(req.mime());
        file.setSize(req.size());
        file.setMinioKey("staging/" + UUID.randomUUID());
        file.setCreatedBy(actor.id());
        storage.ensureBucketExists();
        files.save(file);
        // A cancelled PUT can still finish late. Sweep staging after the signed URL expires.
        db.sql("INSERT INTO library_cleanup VALUES (?, now() + interval '2 hours')").param(file.getMinioKey()).update();
        log(actor, "Bắt đầu tải lên", file, ip);
        return new PresignUploadResponse(file.getId(), file.getMinioKey(), storage.presignPutUrl(file.getMinioKey(), 30));
    }

    private StoredFile locked(Long id) {
        return files.findLockedById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    @Transactional
    public FileItemResponse complete(Long id, UserPrincipal actor, String ip) {
        var file = locked(id);
        if (!actor.id().equals(file.getCreatedBy())) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (!file.isReady()) {
            String key = "library/" + file.getMinioKey().substring("staging/".length());
            storage.verifyAndCopy(file.getMinioKey(), key, file.getSize());
            file.setMinioKey(key);
            file.setReady(true);
            log(actor, "Hoàn tất tải lên", file, ip);
        }
        return item(file);
    }

    @Transactional
    public FileItemResponse move(Long id, FileLocation input, UserPrincipal actor, String ip) {
        var file = locked(id);
        if (!file.isReady()) throw new BusinessException(ErrorCode.NOT_FOUND);
        String old = description(file);
        locate(file, input);
        events.publishEvent(new ActivityEvent(actor.id(), "Sửa tệp", old + " → " + description(file), ip));
        return item(file);
    }

    @Transactional
    public int moveFolder(String from, String to, boolean internal, UserPrincipal actor, String ip) {
        String destination = to.strip().replaceAll("^/+|/+$", "");
        if (from.isBlank() || destination.isEmpty() || destination.equals(from) || destination.startsWith(from + "/"))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn thư mục khác, bên ngoài thư mục nguồn.");
        var scope = files.findBySectionAndReadyTrueAndInternalOrderById("phanmem", internal);
        int moved = 0;
        for (var file : scope) {
            String folder = file.getPrefixPath();
            if (folder.equals(from) || folder.startsWith(from + "/")) {
                locate(file, new FileLocation(destination + folder.substring(from.length()), file.getName(), internal));
                moved++;
            }
        }
        if (moved == 0) throw new BusinessException(ErrorCode.NOT_FOUND, "Thư mục không còn tệp.");
        events.publishEvent(new ActivityEvent(actor.id(), "Chuyển thư mục",
                from + " → " + destination + " (" + moved + " tệp" + (internal ? " nội bộ)" : " dùng chung)"), ip));
        return moved;
    }

    public StoredFile readable(Long id, UserPrincipal actor) {
        var file = files.findById(id).filter(StoredFile::isReady)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (file.isInternal() && !"ADMIN".equals(actor.role())) throw new BusinessException(ErrorCode.FORBIDDEN);
        return file;
    }

    private String description(StoredFile f) {
        return "#" + f.getId() + " " + f.getSection() + "/" + f.getPrefixPath() + "/" + f.getName()
                + (f.isInternal() ? " (Admin)" : " (dùng chung)");
    }

    public void log(UserPrincipal actor, String action, StoredFile file, String ip) {
        events.publishEvent(new ActivityEvent(actor.id(), action, description(file), ip));
    }

    @Transactional
    public void deleteFile(Long id, boolean cancel, UserPrincipal actor, String ip) {
        var file = locked(id);
        if (cancel && file.isReady()) throw new BusinessException(ErrorCode.CONFLICT, "Tệp đã hoàn tất.");
        if (file.isReady()) db.sql("INSERT INTO library_cleanup VALUES (?, now())").param(file.getMinioKey()).update();
        files.delete(file);
        log(actor, file.isReady() ? "Xóa tệp" : "Hủy tải lên", file, ip);
    }

    @Scheduled(fixedDelay = 300000)
    @Transactional
    public void cleanup() {
        for (var stale : files.findTop100ByReadyFalseAndCreatedAtBefore(OffsetDateTime.now().minusHours(2))) {
            files.delete(stale);
        }
        var keys = db.sql("""
                SELECT object_key FROM library_cleanup WHERE remove_after <= now()
                ORDER BY remove_after LIMIT 100 FOR UPDATE SKIP LOCKED
                """).query(String.class).list();
        for (String key : keys) {
            storage.deleteObject(key);
            db.sql("DELETE FROM library_cleanup WHERE object_key=?").param(key).update();
        }
    }
}
