package com.accoffice.library.repository;

import com.accoffice.library.model.Article;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ArticleRepository extends JpaRepository<Article, Long> {
    List<Article> findAllByOrderByUpdatedAtDesc();
}
