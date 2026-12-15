package com.accoffice.einvoice.controller;

import com.accoffice.common.response.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/einvoice")
public class EInvoiceController {

    @GetMapping("/tk01")
    public ApiResponse<Map<String, String>> checkTk01(@RequestParam String code) {
        return ApiResponse.success(Map.of("code", code, "status", "READY_TO_IMPLEMENT"));
    }
}
