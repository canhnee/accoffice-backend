package com.accoffice.common.storage;

import com.accoffice.storage.MinioStorageAdapter;
import io.minio.GetObjectResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Legacy compatibility facade delegating all MinIO operations to {@link MinioStorageAdapter}.
 * Kept only so existing unit/integration mocks continue to compile without importing MinioClient here.
 */
@Service
@RequiredArgsConstructor
public class MinioStorageService {

    private final MinioStorageAdapter adapter;

    public void ensureBucketExists() {
        adapter.ensureBucketExists();
    }

    public String presignPutUrl(String objectKey, int expiryMinutes) {
        return adapter.presignPutUrl(objectKey, expiryMinutes);
    }

    public void verifyAndCopy(String staging, String destination, long expected) {
        adapter.verifyAndCopy(staging, destination, expected);
    }

    public void putDocument(String key, byte[] data) {
        adapter.putBytes(key, data, "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Không lưu được mẫu Word.");
    }

    public void putBytes(String key, byte[] data, String contentType, String errorMessage) {
        adapter.putBytes(key, data, contentType, errorMessage);
    }

    public GetObjectResponse open(String key) {
        return adapter.open(key);
    }

    public void deleteObject(String objectKey) {
        adapter.deleteObject(objectKey);
    }
}
