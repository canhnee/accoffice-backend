package com.accoffice.storage;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import io.minio.BucketExistsArgs;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import io.minio.messages.Item;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class MinioStorageAdapter {

    public record ObjectStat(long size, String etag) {}

    private final MinioClient minioClient;
    private final String bucket;
    private volatile boolean bucketReady;

    public MinioStorageAdapter(
            MinioClient minioClient,
            @Value("${app.minio.bucket}") String bucket
    ) {
        this.minioClient = minioClient;
        this.bucket = bucket;
    }

    public String getBucket() {
        return bucket;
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
        ensureBucketExists();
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

    public ObjectStat statObject(String objectKey) {
        try {
            var stat = minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build());
            return new ObjectStat(stat.size(), stat.etag());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchBucket".equals(code)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy đối tượng trên kho MinIO.");
            }
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không kiểm tra được tệp trên MinIO.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không kiểm tra được tệp trên MinIO.");
        }
    }

    public boolean exists(String objectKey) {
        try {
            minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build());
            return true;
        } catch (ErrorResponseException e) {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchBucket".equals(code)) {
                return false;
            }
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không kiểm tra được tệp trên MinIO.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không kiểm tra được tệp trên MinIO.");
        }
    }

    public ObjectStat verifyAndCopy(String staging, String destination, long expectedSize) {
        try {
            var stat = minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(staging).build());
            if (stat.size() != expectedSize) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Dung lượng đã tải không khớp với tệp đã chọn.");
            }
            var source = CopySource.builder().bucket(bucket).object(staging).matchETag(stat.etag()).build();
            minioClient.copyObject(CopyObjectArgs.builder().bucket(bucket).object(destination).source(source).build());
            return new ObjectStat(stat.size(), stat.etag());
        } catch (BusinessException e) {
            throw e;
        } catch (ErrorResponseException e) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp chưa tải xong hoặc đã thay đổi. Hãy tải lại.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không xác nhận được tệp trên MinIO.");
        }
    }

    public void copyObject(String sourceKey, String destinationKey) {
        try {
            var stat = minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(sourceKey).build());
            var source = CopySource.builder().bucket(bucket).object(sourceKey).matchETag(stat.etag()).build();
            minioClient.copyObject(CopyObjectArgs.builder().bucket(bucket).object(destinationKey).source(source).build());
        } catch (ErrorResponseException e) {
            throw new BusinessException(ErrorCode.CONFLICT, "Không sao chép được tệp nguồn trên MinIO.");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không sao chép được tệp trên MinIO.");
        }
    }

    public void putBytes(String key, byte[] data, String contentType, String errorMessage) {
        ensureBucketExists();
        try {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .contentType(contentType != null && !contentType.isBlank() ? contentType : "application/octet-stream")
                    .stream(new ByteArrayInputStream(data), data.length, -1)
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

    public Map<String, Long> listObjectSizes(String prefix) {
        ensureBucketExists();
        Map<String, Long> out = new LinkedHashMap<>();
        try {
            Iterable<Result<Item>> results = minioClient.listObjects(
                    ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).build()
            );
            for (Result<Item> r : results) {
                Item item = r.get();
                if (!item.isDir()) {
                    out.put(item.objectName(), item.size());
                }
            }
            return out;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không liệt kê được kho MinIO.");
        }
    }
}
