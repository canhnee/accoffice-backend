package com.accoffice.einvoice.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

@Entity
@Table(name = "invoice_album_items")
@Getter
@Setter
@NoArgsConstructor
public class InvoiceAlbumItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String provider;

    @Column(name = "group_name", nullable = false, length = 150)
    private String groupName = "";

    @Column(nullable = false, length = 255)
    private String title;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description = "";

    @Column(name = "sample_image_key", length = 500)
    private String sampleImageKey;

    @Column(name = "sample_image_name", length = 255)
    private String sampleImageName;

    @Column(name = "sample_image_mime", length = 100)
    private String sampleImageMime;

    @Column(name = "quote_pdf_key", length = 500)
    private String quotePdfKey;

    @Column(name = "quote_pdf_name", length = 255)
    private String quotePdfName;

    @Column(name = "quote_pdf_size")
    private Long quotePdfSize;

    @Column(name = "updated_by")
    private Long updatedBy;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @PrePersist
    void onCreate() {
        OffsetDateTime now = OffsetDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
        if (groupName == null) {
            groupName = "";
        }
        if (description == null) {
            description = "";
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = OffsetDateTime.now();
    }
}
