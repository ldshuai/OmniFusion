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
        String safeTitle = templateName == null ? "离线填报表单" : templateName
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
        String html = """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>__TITLE__ - 离线填报表单</title>
                  <style>
                    * { box-sizing: border-box; }
                    body { font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif; background: #0a1022; color: #e9eff8; margin: 0; padding: 24px 16px; }
                    .card { max-width: 880px; margin: 0 auto; background: #111f3a; border: 1px solid #263f66; border-radius: 12px; padding: 24px 28px; box-shadow: 0 18px 48px rgba(2, 6, 18, 0.55); }
                    .head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; border-bottom: 1px solid #263f66; padding-bottom: 14px; margin-bottom: 16px; }
                    h2 { margin: 0 0 6px; color: #edf2ff; font-size: 19px; }
                    .desc { margin: 0; color: #8ea3c2; font-size: 13px; line-height: 1.5; }
                    .pager-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px; background: #0c1830; border: 1px solid #263f66; border-radius: 9px; padding: 10px 14px; margin-bottom: 14px; }
                    .pager-left, .pager-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
                    .page-indicator { font-size: 13px; font-weight: 600; color: #93c5fd; font-variant-numeric: tabular-nums; padding: 0 6px; }
                    .pill-strip { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 16px; }
                    .rec-pill { min-width: 30px; height: 26px; padding: 0 9px; border-radius: 6px; border: 1px solid #263f66; background: #0c1830; color: #c8d6e5; font-size: 12px; font-variant-numeric: tabular-nums; cursor: pointer; }
                    .rec-pill:hover { border-color: #689fff; color: #fff; }
                    .rec-pill.active { background: #165dff; border-color: #689fff; color: #fff; font-weight: 600; }
                    .rec-pill.invalid { border-color: #f87171; color: #fca5a5; background: rgba(248, 113, 113, 0.14); }
                    .grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
                    @media (max-width: 680px) { .grid { grid-template-columns: 1fr; } }
                    .field { display: flex; flex-direction: column; gap: 6px; }
                    .field.full { grid-column: 1 / -1; }
                    label { font-size: 13px; font-weight: 600; color: #dbeafe; }
                    .req { color: #f87171; margin-right: 4px; }
                    input, select, textarea { width: 100%; padding: 9px 11px; border: 1px solid #263f66; border-radius: 7px; font-size: 13px; background: #0a1022; color: #e9eff8; outline: none; }
                    input:focus, select:focus, textarea:focus { border-color: #689fff; box-shadow: 0 0 0 3px rgba(22, 93, 255, 0.18); }
                    .actions { margin-top: 22px; padding-top: 16px; border-top: 1px solid #263f66; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
                    button { padding: 7px 14px; border: 1px solid #355585; background: #17294b; color: #e9eff8; border-radius: 7px; cursor: pointer; font-size: 13px; transition: all 0.15s ease; }
                    button:hover:not(:disabled) { border-color: #689fff; background: #1d3560; }
                    button:disabled { opacity: 0.42; cursor: not-allowed; }
                    .primary { background: linear-gradient(120deg, #689fff, #306fff); border-color: #689fff; color: #fff; font-weight: 600; padding: 9px 20px; }
                    .primary:hover:not(:disabled) { filter: brightness(1.08); }
                    .danger { color: #fca5a5; border-color: rgba(248, 113, 113, 0.36); background: rgba(248, 113, 113, 0.1); }
                    .danger:hover:not(:disabled) { border-color: #f87171; background: rgba(248, 113, 113, 0.18); }
                    .err { color: #fca5a5; background: rgba(248, 113, 113, 0.1); border: 1px solid rgba(248, 113, 113, 0.35); border-radius: 8px; padding: 10px 14px; margin-top: 14px; font-size: 12.5px; white-space: pre-line; display: none; }
                    .err.show { display: block; }
                    .draft-tip { font-size: 12px; color: #6ee7b7; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="head">
                      <div>
                        <h2>__TITLE__（离线多条填报表单）</h2>
                        <p class="desc">支持在无网络环境下通过翻页填写任意条数据，草稿自动暂存浏览器本地；校验通过后导出离线数据包 (.json)，回传至平台「填报任务」即可批量提交审核。</p>
                      </div>
                      <span id="draftTip" class="draft-tip"></span>
                    </div>

                    <div class="pager-bar">
                      <div class="pager-left">
                        <button type="button" id="prevBtn" onclick="goPage(currentIndex - 1)">上一条</button>
                        <span id="pageIndicator" class="page-indicator">第 1 / 1 条</span>
                        <button type="button" id="nextBtn" onclick="goPage(currentIndex + 1)">下一条</button>
                      </div>
                      <div class="pager-right">
                        <button type="button" onclick="addRecord(false)">+ 新增一条</button>
                        <button type="button" onclick="addRecord(true)">复制当前条</button>
                        <button type="button" id="delBtn" class="danger" onclick="deleteRecord()">删除当前条</button>
                      </div>
                    </div>

                    <div id="pillStrip" class="pill-strip"></div>

                    <form id="offlineForm" class="grid"></form>
                    <div id="errBox" class="err"></div>

                    <div class="actions">
                      <span id="summaryText" class="desc">当前共 1 条记录</span>
                      <div style="display:flex;gap:10px;flex-wrap:wrap">
                        <button type="button" onclick="clearDraft()">清空重置</button>
                        <button type="button" class="primary" onclick="exportPackage()">校验并导出全部记录 (.json)</button>
                      </div>
                    </div>
                  </div>
                  <script>
                    const TEMPLATE_ID = __TEMPLATE_ID__;
                    const SCHEMA = __SCHEMA_JSON__;
                    const DRAFT_KEY = 'dc_offline_form_draft_' + TEMPLATE_ID;
                    const formEl = document.getElementById('offlineForm');
                    const errBox = document.getElementById('errBox');
                    const pageIndicator = document.getElementById('pageIndicator');
                    const pillStrip = document.getElementById('pillStrip');
                    const summaryText = document.getElementById('summaryText');
                    const draftTip = document.getElementById('draftTip');

                    let records = [{}];
                    let currentIndex = 0;
                    let invalidSet = new Set();

                    try {
                      const saved = JSON.parse(localStorage.getItem(DRAFT_KEY) || 'null');
                      if (Array.isArray(saved) && saved.length > 0) {
                        records = saved;
                        draftTip.textContent = '已恢复本地草稿 (' + records.length + ' 条)';
                      }
                    } catch (_) {}

                    function buildFormControls() {
                      formEl.innerHTML = '';
                      (SCHEMA.fields || []).forEach(f => {
                        const div = document.createElement('div');
                        div.className = 'field' + ((f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE') ? ' full' : '');
                        const lbl = document.createElement('label');
                        lbl.innerHTML = (f.required ? '<span class="req">*</span>' : '') + (f.label || f.key);
                        div.appendChild(lbl);
                        let ctrl;
                        if ((f.widget === 'SELECT' || f.widget === 'RADIO') && Array.isArray(f.options)) {
                          ctrl = document.createElement('select');
                          ctrl.innerHTML = '<option value="">请选择</option>' + f.options.map(o => `<option value="${String(o).replace(/"/g, '&quot;')}">${o}</option>`).join('');
                        } else if (f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE' || f.widget === 'TEXTAREA') {
                          ctrl = document.createElement('textarea');
                          ctrl.rows = 3;
                        } else {
                          ctrl = document.createElement('input');
                          ctrl.type = f.widget === 'NUMBER' ? 'number' : f.widget === 'DATE' ? 'date' : 'text';
                          if (f.widget === 'GEO_POINT') ctrl.placeholder = '经度,纬度 (如 116.4074,39.9042)';
                        }
                        ctrl.name = f.key;
                        ctrl.addEventListener('input', syncCurrentFromDom);
                        ctrl.addEventListener('change', syncCurrentFromDom);
                        div.appendChild(ctrl);
                        formEl.appendChild(div);
                      });
                    }

                    function saveDraft() {
                      try {
                        localStorage.setItem(DRAFT_KEY, JSON.stringify(records));
                        draftTip.textContent = '草稿已自动保存';
                      } catch (_) {}
                    }

                    function syncCurrentFromDom() {
                      const rec = {};
                      (SCHEMA.fields || []).forEach(f => {
                        const el = formEl.elements[f.key];
                        if (el) rec[f.key] = el.value;
                      });
                      records[currentIndex] = rec;
                      saveDraft();
                    }

                    function renderCurrentRecord() {
                      const rec = records[currentIndex] || {};
                      (SCHEMA.fields || []).forEach(f => {
                        const el = formEl.elements[f.key];
                        if (el) el.value = rec[f.key] != null ? rec[f.key] : '';
                      });
                      pageIndicator.textContent = '第 ' + (currentIndex + 1) + ' / ' + records.length + ' 条';
                      summaryText.textContent = '当前共 ' + records.length + ' 条待导出记录';
                      document.getElementById('prevBtn').disabled = currentIndex === 0;
                      document.getElementById('nextBtn').disabled = currentIndex >= records.length - 1;
                      document.getElementById('delBtn').disabled = records.length <= 1;

                      pillStrip.innerHTML = '';
                      records.forEach((_, idx) => {
                        const btn = document.createElement('button');
                        btn.type = 'button';
                        btn.className = 'rec-pill' + (idx === currentIndex ? ' active' : '') + (invalidSet.has(idx) ? ' invalid' : '');
                        btn.textContent = '#' + (idx + 1);
                        btn.title = '切换到第 ' + (idx + 1) + ' 条记录';
                        btn.onclick = () => goPage(idx);
                        pillStrip.appendChild(btn);
                      });
                    }

                    function goPage(idx) {
                      if (idx < 0 || idx >= records.length) return;
                      syncCurrentFromDom();
                      currentIndex = idx;
                      renderCurrentRecord();
                    }

                    function addRecord(copyCurrent) {
                      syncCurrentFromDom();
                      const next = copyCurrent ? JSON.parse(JSON.stringify(records[currentIndex] || {})) : {};
                      records.splice(currentIndex + 1, 0, next);
                      currentIndex += 1;
                      saveDraft();
                      renderCurrentRecord();
                    }

                    function deleteRecord() {
                      if (records.length <= 1) return;
                      records.splice(currentIndex, 1);
                      if (currentIndex >= records.length) currentIndex = records.length - 1;
                      invalidSet.clear();
                      saveDraft();
                      renderCurrentRecord();
                    }

                    function clearDraft() {
                      if (!confirm('确认清空全部已填写记录？')) return;
                      records = [{}];
                      currentIndex = 0;
                      invalidSet.clear();
                      errBox.classList.remove('show');
                      errBox.textContent = '';
                      localStorage.removeItem(DRAFT_KEY);
                      draftTip.textContent = '已重置';
                      renderCurrentRecord();
                    }

                    function exportPackage() {
                      syncCurrentFromDom();
                      const allErrs = [];
                      invalidSet = new Set();
                      const cleanRecords = records.map((rec, idx) => {
                        const row = {};
                        (SCHEMA.fields || []).forEach(f => {
                          const v = (rec[f.key] != null ? String(rec[f.key]) : '').trim();
                          if (f.required && !v) {
                            allErrs.push('第 ' + (idx + 1) + ' 条：[' + (f.label || f.key) + '] 不能为空');
                            invalidSet.add(idx);
                          }
                          row[f.key] = v;
                        });
                        return row;
                      });

                      if (allErrs.length) {
                        const firstInvalid = Math.min(...Array.from(invalidSet));
                        if (Number.isFinite(firstInvalid)) {
                          currentIndex = firstInvalid;
                        }
                        renderCurrentRecord();
                        errBox.textContent = allErrs.join('\\n');
                        errBox.classList.add('show');
                        return;
                      }

                      errBox.textContent = '';
                      errBox.classList.remove('show');
                      renderCurrentRecord();
                      const pkg = {
                        templateId: TEMPLATE_ID,
                        submitMode: 'OFFLINE_HTML',
                        exportedAt: new Date().toISOString(),
                        recordCount: cleanRecords.length,
                        records: cleanRecords,
                        data: cleanRecords[0]
                      };
                      const blob = new Blob([JSON.stringify(pkg, null, 2)], { type: 'application/json' });
                      const a = document.createElement('a');
                      a.href = URL.createObjectURL(blob);
                      a.download = 'offline_form_data_' + TEMPLATE_ID + '_' + cleanRecords.length + 'rows.json';
                      a.click();
                    }

                    buildFormControls();
                    renderCurrentRecord();
                  </script>
                </body>
                </html>
                """
                .replace("__TITLE__", safeTitle)
                .replace("__TEMPLATE_ID__", String.valueOf(templateId))
                .replace("__SCHEMA_JSON__", schemaJson);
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
