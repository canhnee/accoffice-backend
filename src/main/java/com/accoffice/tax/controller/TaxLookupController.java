package com.accoffice.tax.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.tax.BusinessLookup;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/tax")
public class TaxLookupController {
    private final JdbcClient db;
    private final BusinessLookup businesses;

    public record Price(String label, long price) {}
    public record Province(String code, String name, int count) {}
    public record Commune(String code, String name, String agency, String office) {}

    @GetMapping("/packages")
    public ApiResponse<List<Price>> packages() {
        return ApiResponse.success(db.sql("""
                SELECT p->>'label' AS label, (p->>'price')::bigint AS price
                FROM system_settings, jsonb_array_elements(value_json) p
                WHERE setting_key='vat_diff_packages'
                """).query(Price.class).list());
    }

    @GetMapping("/mst/{mst}")
    public ApiResponse<BusinessLookup.Result> lookupMst(@PathVariable String mst) {
        return ApiResponse.success(businesses.lookup(mst));
    }

    @GetMapping("/bhxh/provinces")
    public ApiResponse<List<Province>> provinces() {
        return ApiResponse.success(db.sql("""
                SELECT ma_tinh AS code, ten_tinh AS name, count(*) AS count
                FROM bhxh GROUP BY ma_tinh, ten_tinh ORDER BY ten_tinh
                """).query(Province.class).list());
    }

    @GetMapping("/bhxh")
    public ApiResponse<List<Commune>> communes(@RequestParam String province) {
        return ApiResponse.success(db.sql("""
                SELECT ma_xa AS code, ten_xa AS name, ma_cq AS agency, ten_cq AS office
                FROM bhxh WHERE ma_tinh=? ORDER BY ten_xa
                """).param(province).query(Commune.class).list());
    }
}
