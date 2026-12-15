package com.accoffice.document.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.document.model.Template;
import com.accoffice.document.repository.TemplateRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/templates")
public class TemplateController {

    private final TemplateRepository templateRepository;

    public TemplateController(TemplateRepository templateRepository) {
        this.templateRepository = templateRepository;
    }

    @GetMapping
    public ApiResponse<List<Template>> list() {
        return ApiResponse.success(templateRepository.findAllByOrderByCategoryAscNameAsc());
    }
}
