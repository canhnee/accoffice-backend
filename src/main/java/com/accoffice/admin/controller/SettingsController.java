package com.accoffice.admin.controller;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequiredArgsConstructor
public class SettingsController {
    private final JdbcClient db;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public record Price(@NotBlank @Size(max = 120) String label,
                        @NotNull @Min(0) @Max(999999999999L) Long price) {}
    public record Entity(@NotBlank @Size(max = 200) String name,
                         @NotBlank @Size(max = 30) String taxCode,
                         @NotBlank @Size(max = 300) String address) {}
    public record Settings(@NotNull Integer vatRate,
                           @NotEmpty @Size(max = 100) List<@NotNull @Valid Price> packages,
                           @NotNull @Size(max = 100) List<@NotNull @Valid Entity> legalEntities) {
        String summary() {
            String prices = packages.stream().map(p -> p.label() + " = " + p.price() + " đ")
                    .collect(Collectors.joining(", "));
            String companies = legalEntities.stream().map(e -> e.name() + " (" + e.taxCode() + ", " + e.address() + ")")
                    .collect(Collectors.joining(", "));
            return "VAT " + vatRate + "% · " + prices + (companies.isEmpty() ? "" : " · " + companies);
        }
    }

    @GetMapping("/api/settings/vat")
    public ApiResponse<Integer> vat() {
        return ApiResponse.success(db.sql("""
                SELECT (value_json->>'rate')::int FROM system_settings WHERE setting_key='default_vat_rate'
                """).query(Integer.class).single());
    }

    @GetMapping("/api/admin/settings")
    public ApiResponse<Settings> get() {
        return ApiResponse.success(read());
    }

    private Settings read() {
        String value = db.sql("""
                SELECT jsonb_build_object('vatRate', vat.value_json->'rate',
                    'packages', prices.value_json, 'legalEntities', companies.value_json)::text
                FROM system_settings vat, system_settings prices, system_settings companies
                WHERE vat.setting_key='default_vat_rate' AND prices.setting_key='vat_diff_packages'
                    AND companies.setting_key='legal_entities'
                """).query(String.class).single();
        try {
            return json.readValue(value, Settings.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Invalid settings", ex);
        }
    }

    @PutMapping("/api/admin/settings")
    @Transactional
    public ApiResponse<Settings> update(@Valid @RequestBody Settings input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        if (!Set.of(0, 5, 8, 10).contains(input.vatRate())
                || input.packages().stream().map(p -> p.label().strip().toLowerCase(Locale.ROOT)).distinct().count()
                    != input.packages().size()
                || input.legalEntities().stream().map(e -> e.taxCode().strip()).distinct().count()
                    != input.legalEntities().size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Kiểm tra VAT, tên gói hoặc mã số thuế bị trùng");
        }
        db.sql("SELECT setting_key FROM system_settings WHERE setting_key='default_vat_rate' FOR UPDATE")
                .query(String.class).single();
        Settings before = read();
        db.sql("""
                UPDATE system_settings SET value_json=jsonb_set(value_json, '{rate}', to_jsonb(?::int)),
                    updated_by=?, updated_at=now() WHERE setting_key='default_vat_rate'
                """).params(input.vatRate(), actor.id()).update();
        write("vat_diff_packages", input.packages(), actor.id());
        write("legal_entities", input.legalEntities(), actor.id());
        events.publishEvent(new ActivityEvent(actor.id(), "Sửa cấu hình",
                before.summary() + " → " + input.summary(), http.getRemoteAddr()));
        return ApiResponse.success(input);
    }

    private void write(String key, Object items, long actor) {
        try {
            db.sql("UPDATE system_settings SET value_json=?::jsonb, updated_by=?, updated_at=now() WHERE setting_key=?")
                    .params(json.writeValueAsString(items), actor, key).update();
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
