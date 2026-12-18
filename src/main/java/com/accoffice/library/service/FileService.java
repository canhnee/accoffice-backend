package com.accoffice.library.service;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.dto.request.FileLocation;
import com.accoffice.library.dto.request.PresignUploadRequest;
import com.accoffice.library.dto.response.FileItemResponse;
import com.accoffice.library.dto.response.PresignUploadResponse;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.storage.StorageAccessPolicy;
import com.accoffice.storage.StorageCleanupJob;
import com.accoffice.storage.StorageCoreService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FileService {
    private static final String VN_ACCENTED =
            "áàảãạăắằẳẵặâấầẩẫậéèẻẽẹêếềểễệíìỉĩịóòỏõọôốồổỗộơớờởỡợúùủũụưứừửữựýỳỷỹỵđ";
    private static final String VN_PLAIN =
            "aaaaaaaaaaaaaaaaaeeeeeeeeeeeiiiiiooooooooooooooooouuuuuuuuuuuyyyyyd";

    private final StoredFileRepository files;
    private final StorageCoreService storage;
    private final StorageAccessPolicy accessPolicy;
    private final StorageCleanupJob cleanupJob;
    private final ApplicationEventPublisher events;
    private final JdbcClient db;
    private final BankDirectory banks;

    private FileItemResponse item(StoredFile f) {
        return new FileItemResponse(f.getId(), f.getSection(), f.getPrefixPath(), f.getName(),
                f.getMime(), f.getSize(), f.isInternal(), f.getCreatedAt());
    }

    public record FilePageResponse(List<FileItemResponse> items, long totalElements, int totalPages,
                                   long totalSize, long branchCount) {}

    public List<FileItemResponse> listBySection(String section, UserPrincipal actor) {
        return files.findCompanyReadyBySection(section).stream()
                .filter(f -> !f.isInternal() || "ADMIN".equals(actor.role())).map(this::item).toList();
    }

    public List<String> listFolders(String section, Boolean internal, UserPrincipal actor) {
        boolean isAdmin = "ADMIN".equals(actor.role());
        if (Boolean.TRUE.equals(internal) && !isAdmin) return List.of();
        StringBuilder sql = new StringBuilder(
                "SELECT DISTINCT prefix_path FROM files WHERE ready = TRUE AND status = 'READY' AND owner_id IS NULL AND scope IN ('SHARED', 'INTERNAL') AND prefix_path <> ''");
        List<Object> params = new ArrayList<>();
        if (section != null && !section.isBlank() && !"all".equals(section)) {
            sql.append(" AND section = ?");
            params.add(section);
        }
        if (internal != null) {
            sql.append(" AND is_internal = ?");
            params.add(internal);
        } else if (!isAdmin) {
            sql.append(" AND is_internal = FALSE");
        }
        sql.append(" ORDER BY prefix_path ASC");
        var spec = db.sql(sql.toString());
        for (Object p : params) spec = spec.param(p);
        List<String> raw = spec.query(String.class).list();
        Set<String> allPaths = new LinkedHashSet<>();
        for (String path : raw) {
            String[] parts = path.split("/");
            StringBuilder cur = new StringBuilder();
            for (String part : parts) {
                if (part.isEmpty()) continue;
                if (!cur.isEmpty()) cur.append('/');
                cur.append(part);
                allPaths.add(cur.toString());
            }
        }
        return new ArrayList<>(allPaths);
    }

    private static String fold(String input) {
        if (input == null) return "";
        return Normalizer.normalize(input, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd').replace('Đ', 'D')
                .toLowerCase(Locale.ROOT).trim();
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public FilePageResponse search(String section, Boolean internal, String folder, String q,
                                   int page, int size, UserPrincipal actor) {
        return search(section, internal, folder, q, null, null, page, size, actor);
    }

    public FilePageResponse search(String section, Boolean internal, String folder, String q,
                                   String fileType, String sort,
                                   int page, int size, UserPrincipal actor) {
        boolean isAdmin = "ADMIN".equals(actor.role());
        if (Boolean.TRUE.equals(internal) && !isAdmin) {
            return new FilePageResponse(List.of(), 0, 0, 0, 0);
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(size, 1), 100);
        String cleanFolder = folder == null ? "" : folder.strip().replaceAll("^/+|/+$", "");
        String cleanQ = q == null ? "" : q.strip();

        StringBuilder where = new StringBuilder(" WHERE ready = TRUE AND status = 'READY' AND owner_id IS NULL AND scope IN ('SHARED', 'INTERNAL')");
        List<Object> params = new ArrayList<>();

        if (section != null && !section.isBlank() && !"all".equals(section)) {
            where.append(" AND section = ?");
            params.add(section);
        }
        if (internal != null) {
            where.append(" AND is_internal = ?");
            params.add(internal);
        } else if (!isAdmin) {
            where.append(" AND is_internal = FALSE");
        }
        if (!cleanFolder.isEmpty()) {
            where.append(" AND (prefix_path = ? OR prefix_path LIKE ? ESCAPE '\\')");
            params.add(cleanFolder);
            params.add(escapeLike(cleanFolder) + "/%");
        }
        if (!cleanQ.isEmpty()) {
            String foldedQ = fold(cleanQ);
            String foldedLike = "%" + escapeLike(foldedQ) + "%";
            String nameFoldExpr = "translate(LOWER(name), '" + VN_ACCENTED + "', '" + VN_PLAIN + "')";
            String pathFoldExpr = "translate(LOWER(prefix_path), '" + VN_ACCENTED + "', '" + VN_PLAIN + "')";
            List<String> matchedBankCodes = banks.names.entrySet().stream()
                    .filter(e -> fold(e.getKey() + " " + e.getValue()).contains(foldedQ))
                    .map(java.util.Map.Entry::getKey)
                    .toList();
            if (matchedBankCodes.isEmpty()) {
                where.append(" AND (").append(nameFoldExpr).append(" LIKE ? ESCAPE '\\' OR ").append(pathFoldExpr).append(" LIKE ? ESCAPE '\\')");
                params.add(foldedLike);
                params.add(foldedLike);
            } else {
                String placeholders = String.join(",", java.util.Collections.nCopies(matchedBankCodes.size(), "?"));
                where.append(" AND (").append(nameFoldExpr).append(" LIKE ? ESCAPE '\\' OR ").append(pathFoldExpr)
                     .append(" LIKE ? ESCAPE '\\' OR (section = 'bieumau' AND prefix_path IN (")
                     .append(placeholders).append(")))");
                params.add(foldedLike);
                params.add(foldedLike);
                params.addAll(matchedBankCodes);
            }
        }
        String normalizedType = fileType == null ? "" : fileType.strip().toLowerCase(Locale.ROOT);
        switch (normalizedType) {
            case "pdf" -> where.append(" AND LOWER(name) LIKE '%.pdf'");
            case "doc" -> where.append(" AND (LOWER(name) LIKE '%.doc' OR LOWER(name) LIKE '%.docx' OR LOWER(name) LIKE '%.xls' OR LOWER(name) LIKE '%.xlsx' OR LOWER(name) LIKE '%.csv' OR LOWER(name) LIKE '%.odt')");
            case "image" -> where.append(" AND (LOWER(name) LIKE '%.png' OR LOWER(name) LIKE '%.jpg' OR LOWER(name) LIKE '%.jpeg' OR LOWER(name) LIKE '%.webp' OR LOWER(name) LIKE '%.gif')");
            case "archive" -> where.append(" AND (LOWER(name) LIKE '%.zip' OR LOWER(name) LIKE '%.rar' OR LOWER(name) LIKE '%.7z')");
            case "other" -> where.append(" AND NOT (LOWER(name) LIKE '%.pdf' OR LOWER(name) LIKE '%.doc' OR LOWER(name) LIKE '%.docx' OR LOWER(name) LIKE '%.xls' OR LOWER(name) LIKE '%.xlsx' OR LOWER(name) LIKE '%.csv' OR LOWER(name) LIKE '%.odt' OR LOWER(name) LIKE '%.png' OR LOWER(name) LIKE '%.jpg' OR LOWER(name) LIKE '%.jpeg' OR LOWER(name) LIKE '%.webp' OR LOWER(name) LIKE '%.gif' OR LOWER(name) LIKE '%.zip' OR LOWER(name) LIKE '%.rar' OR LOWER(name) LIKE '%.7z')");
            default -> {}
        }

        var countSpec = db.sql("SELECT COUNT(*), COALESCE(SUM(size), 0) FROM files" + where);
        for (Object p : params) countSpec = countSpec.param(p);
        long[] stats = countSpec.query((rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)}).single();
        long totalElements = stats[0];
        long totalSize = stats[1];
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / safeSize);

        long branchCount = 0;
        if (!cleanFolder.isEmpty()) {
            StringBuilder bSql = new StringBuilder(
                    "SELECT COUNT(*) FROM files WHERE ready = TRUE AND status = 'READY' AND owner_id IS NULL AND scope IN ('SHARED', 'INTERNAL') AND (prefix_path = ? OR prefix_path LIKE ? ESCAPE '\\')");
            List<Object> bParams = new ArrayList<>();
            bParams.add(cleanFolder);
            bParams.add(escapeLike(cleanFolder) + "/%");
            if (section != null && !section.isBlank() && !"all".equals(section)) {
                bSql.append(" AND section = ?");
                bParams.add(section);
            }
            if (internal != null) {
                bSql.append(" AND is_internal = ?");
                bParams.add(internal);
            } else if (!isAdmin) {
                bSql.append(" AND is_internal = FALSE");
            }
            var bSpec = db.sql(bSql.toString());
            for (Object p : bParams) bSpec = bSpec.param(p);
            branchCount = bSpec.query(Long.class).single();
        }

        String orderBy = switch (sort == null ? "" : sort.strip().toLowerCase(Locale.ROOT)) {
            case "newest" -> " ORDER BY created_at DESC, id DESC";
            case "oldest" -> " ORDER BY created_at ASC, id ASC";
            case "name_asc" -> " ORDER BY LOWER(name) ASC, id ASC";
            case "name_desc" -> " ORDER BY LOWER(name) DESC, id DESC";
            case "size_desc" -> " ORDER BY size DESC, id DESC";
            case "size_asc" -> " ORDER BY size ASC, id ASC";
            default -> " ORDER BY prefix_path ASC, name ASC, id ASC";
        };

        var listSpec = db.sql("""
                SELECT id, section, prefix_path, name, mime, size, is_internal, created_at
                FROM files""" + where + orderBy + " LIMIT ? OFFSET ?");
        for (Object p : params) listSpec = listSpec.param(p);
        listSpec = listSpec.param(safeSize).param((long) safePage * safeSize);

        List<FileItemResponse> items = listSpec.query((rs, rowNum) -> new FileItemResponse(
                rs.getLong("id"),
                rs.getString("section"),
                rs.getString("prefix_path"),
                rs.getString("name"),
                rs.getString("mime"),
                rs.getLong("size"),
                rs.getBoolean("is_internal"),
                rs.getObject("created_at", OffsetDateTime.class)
        )).list();

        return new FilePageResponse(items, totalElements, totalPages, totalSize, branchCount);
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
        file.setScope(input.internal() ? "INTERNAL" : "SHARED");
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
        file.setReady(false);
        file.setStatus("UPLOADING");
        file.setOwnerId(null);
        file.setSourceModule("LIB");
        file.setCreatedBy(actor.id());
        storage.ensureBucketExists();
        files.save(file);
        // A cancelled PUT can still finish late. Sweep staging after the signed URL expires.
        cleanupJob.enqueueCleanup(file.getMinioKey(), 2);
        log(actor, "Bắt đầu tải lên", file, ip);
        return new PresignUploadResponse(file.getId(), file.getMinioKey(), storage.presignCompanyPut(file.getMinioKey(), 30));
    }

    private StoredFile locked(Long id) {
        return files.findLockedById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    @Transactional
    public FileItemResponse complete(Long id, UserPrincipal actor, String ip) {
        var file = locked(id);
        accessPolicy.requireCompanyManageable(file, actor);
        if (!actor.id().equals(file.getCreatedBy())) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (!file.isReady()) {
            String key = "library/" + file.getMinioKey().substring("staging/".length());
            storage.verifyAndCopy(file.getMinioKey(), key, file.getSize());
            file.setMinioKey(key);
            file.setReady(true);
            file.setStatus("READY");
            file.setCurrentVersion(1);
            log(actor, "Hoàn tất tải lên", file, ip);
        }
        return item(file);
    }

    @Transactional
    public FileItemResponse move(Long id, FileLocation input, UserPrincipal actor, String ip) {
        var file = locked(id);
        accessPolicy.requireCompanyManageable(file, actor);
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
        var scope = files.findCompanyReadyForMove("phanmem", internal);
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
        var file = files.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        accessPolicy.requireCompanyReadable(file, actor);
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
        accessPolicy.requireCompanyManageable(file, actor);
        if (cancel && file.isReady()) throw new BusinessException(ErrorCode.CONFLICT, "Tệp đã hoàn tất.");
        if (file.isReady()) cleanupJob.enqueueCleanup(file.getMinioKey(), 0);
        files.delete(file);
        log(actor, file.isReady() ? "Xóa tệp" : "Hủy tải lên", file, ip);
    }

    public void cleanup() {
        cleanupJob.cleanup();
    }
}
