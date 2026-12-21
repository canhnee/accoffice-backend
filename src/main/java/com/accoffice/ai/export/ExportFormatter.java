package com.accoffice.ai.export;

import java.util.List;

/**
 * Pluggable export formatter contract so Wave 3 supports Excel (.xlsx) today
 * and future Word (.docx) / PDF (.pdf) templates can plug in without modifying the orchestrator.
 */
public interface ExportFormatter {
    String format();
    String contentType();
    String extension();
    byte[] render(ExportData data) throws Exception;

    record ExportData(
            String title,
            String scopeLabel,
            String filterCriteria,
            String sourceLabel,
            String lookupTimeLabel,
            String exportedAtLabel,
            List<String> columns,
            List<List<String>> rows,
            int errorRowCount
    ) {}
}
