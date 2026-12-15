package com.accoffice.document.repository;

import com.accoffice.document.model.Template;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TemplateRepository extends JpaRepository<Template, Long> {
    List<Template> findAllByOrderByCategoryAscNameAsc();
}
