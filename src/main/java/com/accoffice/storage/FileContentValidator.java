package com.accoffice.storage;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Validates uploaded file content (magic bytes and structural decoding) before writing to MinIO.
 */
public final class FileContentValidator {

    private static final Set<String> ALLOWED_IMAGE_MIMES = Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/gif"
    );

    private FileContentValidator() {}

    public static void validatePdf(byte[] bytes, String filename, String contentType, long maxBytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp PDF không được để trống.");
        }
        if (bytes.length > maxBytes) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp PDF vượt quá giới hạn dung lượng cho phép.");
        }
        String lowerName = filename == null ? "" : filename.toLowerCase(Locale.ROOT).strip();
        if (lowerName.isEmpty() || !lowerName.endsWith(".pdf")) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp phải có phần mở rộng .pdf.");
        }
        if (contentType != null && !contentType.isBlank()) {
            String mime = contentType.toLowerCase(Locale.ROOT).strip();
            if (!mime.equals("application/pdf")
                    && !mime.equals("application/x-pdf")
                    && !mime.equals("application/octet-stream")) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Định dạng MIME của tệp không phải PDF hợp lệ.");
            }
        }
        if (!isValidPdfStructure(bytes)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Nội dung tệp không phải cấu trúc PDF hợp lệ hoặc tệp đã bị hỏng.");
        }
    }

    public static String validateImage(byte[] bytes, String filename, String contentType, long maxBytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp ảnh không được để trống.");
        }
        if (bytes.length > maxBytes) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp ảnh vượt quá giới hạn dung lượng cho phép.");
        }
        String claimedExtMime = mimeFromImageExtension(filename);
        String claimedHeaderMime = normalizeImageMime(contentType);
        if (contentType != null && !contentType.isBlank()) {
            String rawMime = contentType.toLowerCase(Locale.ROOT).strip();
            if (!rawMime.equals("application/octet-stream") && claimedHeaderMime.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Ảnh chỉ hỗ trợ định dạng PNG, JPG, WEBP hoặc GIF.");
            }
        }
        if (claimedExtMime.isEmpty() && claimedHeaderMime.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Ảnh chỉ hỗ trợ định dạng PNG, JPG, WEBP hoặc GIF.");
        }

        String actualMime = detectImageFormat(bytes);
        if (actualMime.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Nội dung tệp không phải ảnh PNG, JPG, WEBP hoặc GIF hợp lệ.");
        }
        if (!claimedExtMime.isEmpty() && !claimedExtMime.equals(actualMime)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Đuôi tệp ảnh không khớp với định dạng nội dung thực tế.");
        }
        if (!claimedHeaderMime.isEmpty() && !claimedHeaderMime.equals(actualMime)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "MIME của ảnh không khớp với định dạng nội dung thực tế.");
        }
        return actualMime;
    }

    private static boolean isValidPdfStructure(byte[] bytes) {
        if (bytes.length < 16) {
            return false;
        }
        int headerSearchLen = Math.min(bytes.length, 1024);
        String head = new String(bytes, 0, headerSearchLen, StandardCharsets.ISO_8859_1);
        int pdfIdx = head.indexOf("%PDF-");
        if (pdfIdx < 0 || pdfIdx + 7 >= head.length()) {
            return false;
        }
        char major = head.charAt(pdfIdx + 5);
        char dot = head.charAt(pdfIdx + 6);
        char minor = head.charAt(pdfIdx + 7);
        if ((major != '1' && major != '2') || dot != '.' || !Character.isDigit(minor)) {
            return false;
        }

        int tailStart = Math.max(0, bytes.length - 2048);
        String tail = new String(bytes, tailStart, bytes.length - tailStart, StandardCharsets.ISO_8859_1);
        if (!tail.contains("%%EOF")) {
            return false;
        }

        String whole = bytes.length <= 256 * 1024
                ? new String(bytes, StandardCharsets.ISO_8859_1)
                : head + tail;
        boolean hasObjects = whole.contains(" obj") && whole.contains("endobj");
        boolean hasXrefOrRoot = whole.contains("xref") || whole.contains("/Root") || whole.contains("/Type");
        return hasObjects || hasXrefOrRoot;
    }

    private static String detectImageFormat(byte[] bytes) {
        if (isPng(bytes)) {
            return canDecodeImageIO(bytes) ? "image/png" : "";
        }
        if (isJpeg(bytes)) {
            return canDecodeImageIO(bytes) ? "image/jpeg" : "";
        }
        if (isGif(bytes)) {
            return canDecodeImageIO(bytes) ? "image/gif" : "";
        }
        if (isWebp(bytes)) {
            return "image/webp";
        }
        return "";
    }

    private static boolean canDecodeImageIO(byte[] bytes) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            return img != null && img.getWidth() > 0 && img.getHeight() > 0;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean isPng(byte[] b) {
        return b.length >= 8
                && (b[0] & 0xFF) == 0x89
                && b[1] == 0x50
                && b[2] == 0x4E
                && b[3] == 0x47
                && b[4] == 0x0D
                && b[5] == 0x0A
                && b[6] == 0x1A
                && b[7] == 0x0A;
    }

    private static boolean isJpeg(byte[] b) {
        return b.length >= 4
                && (b[0] & 0xFF) == 0xFF
                && (b[1] & 0xFF) == 0xD8
                && (b[2] & 0xFF) == 0xFF
                && (b[b.length - 2] & 0xFF) == 0xFF
                && (b[b.length - 1] & 0xFF) == 0xD9;
    }

    private static boolean isGif(byte[] b) {
        if (b.length < 6) {
            return false;
        }
        String sig = new String(b, 0, 6, StandardCharsets.US_ASCII);
        return sig.equals("GIF87a") || sig.equals("GIF89a");
    }

    private static boolean isWebp(byte[] b) {
        if (b.length < 16) {
            return false;
        }
        String riff = new String(b, 0, 4, StandardCharsets.US_ASCII);
        String webp = new String(b, 8, 4, StandardCharsets.US_ASCII);
        if (!riff.equals("RIFF") || !webp.equals("WEBP")) {
            return false;
        }
        String chunk = new String(b, 12, 4, StandardCharsets.US_ASCII);
        return chunk.equals("VP8 ") || chunk.equals("VP8L") || chunk.equals("VP8X");
    }

    private static String normalizeImageMime(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return "";
        }
        String lower = contentType.toLowerCase(Locale.ROOT).strip();
        if (lower.equals("image/jpg")) {
            return "image/jpeg";
        }
        return ALLOWED_IMAGE_MIMES.contains(lower) ? lower : "";
    }

    private static String mimeFromImageExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }
        String lower = filename.toLowerCase(Locale.ROOT).strip();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "";
    }
}

