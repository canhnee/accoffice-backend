package com.accoffice.common.storage;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class MinioStorageService {

    private final MinioClient minioClient;
    private final String bucket;
    private volatile boolean bucketReady;

    public MinioStorageService(
            MinioClient minioClient,
            @Value("${app.minio.bucket}") String bucket
    ) {
        this.minioClient = minioClient;
        this.bucket = bucket;
    }

    public void ensureBucketExists() {
        if (bucketReady) {
            return;
        }
        try {
            boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
            bucketReady = true;
        } catch (Exception e) {
            throw new IllegalStateException("Không thể khởi tạo MinIO bucket: " + bucket, e);
        }
    }

    public String presignPutUrl(String objectKey, int expiryMinutes) {
        try {
            return minioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.PUT)
                            .bucket(bucket)
                            .object(objectKey)
                            .expiry(expiryMinutes, TimeUnit.MINUTES)
                            .build()
            );
        } catch (Exception e) {
            throw new IllegalStateException("Không thể tạo presigned upload URL", e);
        }
    }

    public void verifyAndCopy(String staging, String destination, long expected) {
        try {
            var stat = minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(staging).build());
            if (stat.size() != expected) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Dung lượng đã tải không khớp với tệp đã chọn.");
            }
            // A still-valid PUT URL must never overwrite a published object.
            var source = CopySource.builder().bucket(bucket).object(staging).matchETag(stat.etag()).build();
            minioClient.copyObject(CopyObjectArgs.builder().bucket(bucket).object(destination).source(source).build());
        } catch (BusinessException e) {
            throw e;
        } catch (ErrorResponseException e) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp chưa tải xong hoặc đã thay đổi. Hãy tải lại.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không xác nhận được tệp trên MinIO.");
        }
    }

    public void putDocument(String key, byte[] data) {
        putBytes(key, data, "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Không lưu được mẫu Word.");
    }

    public void putBytes(String key, byte[] data, String contentType, String errorMessage) {
        ensureBucketExists();
        try {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .contentType(contentType != null && !contentType.isBlank() ? contentType : "application/octet-stream")
                    .stream(new java.io.ByteArrayInputStream(data), data.length, -1)
                    .build());
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, errorMessage);
        }
    }

    public GetObjectResponse open(String key) {
        try {
            return minioClient.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (ErrorResponseException e) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy nội dung tệp.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không đọc được kho MinIO.");
        }
    }

    public void deleteObject(String objectKey) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchBucket".equals(code)) {
                return;
            }
            throw new IllegalStateException("Không thể xóa tệp trên MinIO: " + objectKey, e);
        } catch (Exception e) {
            throw new IllegalStateException("Không thể xóa tệp trên MinIO: " + objectKey, e);
        }
    }
}
