package com.datacollect.service;

import com.datacollect.service.delivery.DeliveryExportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class DataServiceStage2Test {
    private final DeliveryExportService exportService = new DeliveryExportService(
            null, null, null, null, null, new ObjectMapper(), "datacollect-files");

    @Test
    void exportRenderShouldSupportCsvJsonAndExcel() {
        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("id", 1);
        row1.put("customer", "张*");
        row1.put("phone", "138****5678");
        row1.put("note", "含逗号,测试");

        List<Map<String, Object>> rows = List.of(row1);

        byte[] csvBytes = exportService.renderBytes(rows, "CSV");
        String csv = new String(csvBytes, StandardCharsets.UTF_8);
        assertTrue(csv.contains("id,customer,phone,note"));
        assertTrue(csv.contains("\"含逗号,测试\""));

        byte[] jsonBytes = exportService.renderBytes(rows, "JSON");
        String json = new String(jsonBytes, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"phone\" : \"138****5678\""));

        byte[] xlsxBytes = exportService.renderBytes(rows, "EXCEL");
        assertTrue(xlsxBytes.length > 100);
        // XLSX is a ZIP archive starting with PK\x03\x04
        assertEquals('P', (char) xlsxBytes[0]);
        assertEquals('K', (char) xlsxBytes[1]);
    }
}
