package com.accoffice.einvoice.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record InvoiceAlbumMetadata(
        @NotBlank(message = "Nhà cung cấp không được để trống")
        @Size(max = 100, message = "Nhà cung cấp tối đa 100 ký tự")
        String provider,

        @Size(max = 150, message = "Tên nhóm tối đa 150 ký tự")
        String groupName,

        @NotBlank(message = "Tiêu đề mẫu không được để trống")
        @Size(max = 255, message = "Tiêu đề mẫu tối đa 255 ký tự")
        String title,

        @Size(max = 5000, message = "Mô tả tối đa 5000 ký tự")
        String description,

        Boolean removeImage,
        Boolean removeQuotePdf
) {
}
