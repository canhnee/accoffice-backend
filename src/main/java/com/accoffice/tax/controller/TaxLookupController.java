package com.accoffice.tax.controller;

import com.accoffice.common.response.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/tax")
public class TaxLookupController {

    @GetMapping("/mst/{mst}")
    public ApiResponse<Map<String, String>> lookupMst(@PathVariable String mst) {
        return ApiResponse.success(Map.of("mst", mst, "status", "READY_TO_IMPLEMENT"));
    }

    @GetMapping("/bhxh/provinces")
    public ApiResponse<Object[]> bhxhProvinces() {
        return ApiResponse.success(new Object[0]);
    }
}
