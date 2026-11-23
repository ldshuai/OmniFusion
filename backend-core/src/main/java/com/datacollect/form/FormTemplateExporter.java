package com.datacollect.form;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
public class FormTemplateExporter {
    private final ObjectMapper objectMapper;

    public FormTemplateExporter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @SuppressWarnings("unchecked")
    public byte[] exportExcelTemplate(String templateName, Map<String, Object> schema) throws Exception {
        List<Map<String, Object>> fields = (List<Map<String, Object>>) schema.getOrDefault("fields", List.of());
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("数据填报模板");
            CellStyle headerStyle = wb.createCellStyle();
            Font font = wb.createFont();
            font.setBold(true);
            headerStyle.setFont(font);
            headerStyle.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            Row keyRow = sheet.createRow(0);
            Row labelRow = sheet.createRow(1);
            DataValidationHelper dvHelper = sheet.getDataValidationHelper();

            for (int i = 0; i < fields.size(); i++) {
                Map<String, Object> f = fields.get(i);
                String key = String.valueOf(f.getOrDefault("key", "col_" + i));
                String label = String.valueOf(f.getOrDefault("label", key));
                boolean req = Boolean.TRUE.equals(f.get("required"));

                Cell c0 = keyRow.createCell(i);
                c0.setCellValue(key);
                c0.setCellStyle(headerStyle);

                Cell c1 = labelRow.createCell(i);
                c1.setCellValue((req ? "* " : "") + label);
                c1.setCellStyle(headerStyle);
                sheet.setColumnWidth(i, 20 * 256);

                if (f.get("options") instanceof List<?> opts && !opts.isEmpty()) {
                    String[] arr = opts.stream().map(Object::toString).toArray(String[]::new);
                    DataValidationConstraint constraint = dvHelper.createExplicitListConstraint(arr);
                    sheet.addValidationData(dvHelper.createValidation(constraint, new CellRangeAddressList(2, 500, i, i)));
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    public byte[] exportOfflineHtml(Long templateId, String templateName, Map<String, Object> schema) throws Exception {
        String schemaJson = objectMapper.writeValueAsString(schema);
        String html = """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <title>%s - 离线填报表单</title>
                  <style>
                    body { font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif; background: #f5f7fa; margin: 0; padding: 24px; }
                    .card { max-width: 820px; margin: 0 auto; background: #fff; border-radius: 10px; padding: 28px; box-shadow: 0 2px 12px rgba(0,0,0,0.06); }
                    h2 { margin-top: 0; color: #1677ff; }
                    .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
                    .field { display: flex; flex-direction: column; gap: 6px; }
                    label { font-size: 13px; font-weight: 600; color: #333; }
                    .req { color: #ff4d4f; margin-right: 4px; }
                    input, select, textarea { padding: 8px 10px; border: 1px solid #d9d9d9; border-radius: 6px; font-size: 13px; }
                    .actions { margin-top: 24px; display: flex; gap: 12px; }
                    button { padding: 10px 20px; border: none; border-radius: 6px; cursor: pointer; font-size: 14px; }
                    .primary { background: #1677ff; color: #fff; }
                    .err { color: #ff4d4f; margin-top: 12px; font-size: 13px; white-space: pre-line; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <h2>%s（离线填报表单）</h2>
                    <p style="color:#8c8c8c;font-size:13px">本表单可在无网络环境下填写，校验通过后点击下方按钮导出离线数据包 (.json)，网络恢复后上传至平台完成入库。</p>
                    <form id="offlineForm" class="grid"></form>
                    <div id="errBox" class="err"></div>
                    <div class="actions">
                      <button type="button" class="primary" onclick="exportPackage()">校验并导出离线数据包 (.json)</button>
                    </div>
                  </div>
                  <script>
                    const TEMPLATE_ID = %d;
                    const SCHEMA = %s;
                    const formEl = document.getElementById('offlineForm');
                    (SCHEMA.fields || []).forEach(f => {
                      const div = document.createElement('div');
                      div.className = 'field';
                      const lbl = document.createElement('label');
                      lbl.innerHTML = (f.required ? '<span class="req">*</span>' : '') + (f.label || f.key);
                      div.appendChild(lbl);
                      let ctrl;
                      if (f.widget === 'SELECT' && Array.isArray(f.options)) {
                        ctrl = document.createElement('select');
                        ctrl.innerHTML = '<option value="">请选择</option>' + f.options.map(o => `<option value="${o}">${o}</option>`).join('');
                      } else if (f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE') {
                        ctrl = document.createElement('textarea');
                        ctrl.rows = 3;
                      } else {
                        ctrl = document.createElement('input');
                        ctrl.type = f.widget === 'NUMBER' ? 'number' : f.widget === 'DATE' ? 'date' : 'text';
                        if (f.widget === 'GEO_POINT') ctrl.placeholder = '经度,纬度 (如 116.4074,39.9042)';
                      }
                      ctrl.name = f.key;
                      div.appendChild(ctrl);
                      formEl.appendChild(div);
                    });

                    function exportPackage() {
                      const fd = new FormData(formEl);
                      const data = {};
                      const errs = [];
                      (SCHEMA.fields || []).forEach(f => {
                        const v = (fd.get(f.key) || '').toString().trim();
                        if (f.required && !v) errs.push('[' + (f.label || f.key) + '] 不能为空');
                        data[f.key] = v;
                      });
                      const errBox = document.getElementById('errBox');
                      if (errs.length) { errBox.textContent = errs.join('\\n'); return; }
                      errBox.textContent = '';
                      const pkg = { templateId: TEMPLATE_ID, submitMode: 'OFFLINE_HTML', exportedAt: new Date().toISOString(), data };
                      const blob = new Blob([JSON.stringify(pkg, null, 2)], { type: 'application/json' });
                      const a = document.createElement('a');
                      a.href = URL.createObjectURL(blob);
                      a.download = 'offline_form_data_' + TEMPLATE_ID + '.json';
                      a.click();
                    }
                  </script>
                </body>
                </html>
                """.formatted(templateName, templateName, templateId, schemaJson);
        return html.getBytes(StandardCharsets.UTF_8);
    }

    public byte[] exportErrorExcel(List<Map<String, Object>> errorRows) throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("导入异常数据");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("行号");
            header.createCell(1).setCellValue("异常原因");
            header.createCell(2).setCellValue("原始数据 JSON");
            for (int i = 0; i < errorRows.size(); i++) {
                Map<String, Object> er = errorRows.get(i);
                Row r = sheet.createRow(i + 1);
                r.createCell(0).setCellValue(String.valueOf(er.get("row_no")));
                r.createCell(1).setCellValue(String.valueOf(er.get("error_reason")));
                r.createCell(2).setCellValue(String.valueOf(er.get("raw_row_json")));
            }
            wb.write(out);
            return out.toByteArray();
        }
    }
}
