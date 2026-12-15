package com.accoffice.signing.controller;

import com.accoffice.common.response.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/signing")
public class SigningController {

    @GetMapping("/health")
    public ApiResponse<Map<String, String>> status() {
        return ApiResponse.success(Map.of("module", "signing", "status", "READY"));
    }
}
