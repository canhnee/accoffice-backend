package com.accoffice.einvoice.repository;

import com.accoffice.einvoice.model.InvoiceAlbumItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface InvoiceAlbumItemRepository extends JpaRepository<InvoiceAlbumItem, Long> {

    @Query("""
            SELECT i FROM InvoiceAlbumItem i
            WHERE (:provider = '' OR LOWER(i.provider) = LOWER(:provider))
              AND (:groupName = '' OR LOWER(i.groupName) = LOWER(:groupName))
              AND (
                    :q = ''
                    OR LOWER(i.title) LIKE LOWER(CONCAT('%', :q, '%'))
                    OR LOWER(i.description) LIKE LOWER(CONCAT('%', :q, '%'))
                    OR LOWER(i.provider) LIKE LOWER(CONCAT('%', :q, '%'))
                    OR LOWER(i.groupName) LIKE LOWER(CONCAT('%', :q, '%'))
                  )
            ORDER BY i.updatedAt DESC, i.id DESC
            """)
    List<InvoiceAlbumItem> search(
            @Param("provider") String provider,
            @Param("groupName") String groupName,
            @Param("q") String q
    );
}
