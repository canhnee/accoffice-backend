INSERT INTO system_settings (setting_key, value_json)
VALUES
    ('default_vat_rate', '{"rate": 8, "effectiveUntil": "2026-12-31"}'::jsonb),
    ('vat_diff_packages', '[{"label":"Gói 6 tháng","price":648000},{"label":"Gói 1 năm","price":756000},{"label":"Gói 2 năm","price":864000},{"label":"Gói 3+4 năm","price":1080000}]'::jsonb)
ON CONFLICT (setting_key) DO NOTHING;
