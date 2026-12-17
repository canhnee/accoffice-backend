package com.accoffice.einvoice.dto;

import com.accoffice.einvoice.model.InvoiceAlbumItem;

import java.time.OffsetDateTime;

public record InvoiceAlbumItemResponse(
        Long id,
        String provider,
        String groupName,
        String title,
        String description,
        boolean hasImage,
        String sampleImageName,
        String sampleImageMime,
        String imageUrl,
        boolean hasQuotePdf,
        String quotePdfName,
        Long quotePdfSize,
        String quotePdfUrl,
        Long updatedBy,
        OffsetDateTime updatedAt,
        OffsetDateTime createdAt
) {
    public static InvoiceAlbumItemResponse from(InvoiceAlbumItem item) {
        boolean hasImage = item.getSampleImageKey() != null && !item.getSampleImageKey().isBlank();
        boolean hasQuotePdf = item.getQuotePdfKey() != null && !item.getQuotePdfKey().isBlank();
        return new InvoiceAlbumItemResponse(
                item.getId(),
                item.getProvider(),
                item.getGroupName(),
                item.getTitle(),
                item.getDescription(),
                hasImage,
                item.getSampleImageName(),
                item.getSampleImageMime(),
                hasImage ? "/api/einvoice/album/" + item.getId() + "/image" : null,
                hasQuotePdf,
                item.getQuotePdfName(),
                item.getQuotePdfSize(),
                hasQuotePdf ? "/api/einvoice/album/" + item.getId() + "/quote-pdf" : null,
                item.getUpdatedBy(),
                item.getUpdatedAt(),
                item.getCreatedAt()
        );
    }
}
