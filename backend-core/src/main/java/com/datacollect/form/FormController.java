package com.datacollect.form;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/form")
public class FormController {
    private final FormService formService;

    public FormController(FormService formService) {
        this.formService = formService;
    }

    public record SaveTemplateReq(@NotBlank String name, String mode, Long datasourceId, String targetTable, Map<String, Object> schema) {}
    public record FromDsReq(@NotNull Long datasourceId, @NotBlank String tableName) {}
    public record CreateTaskReq(@NotNull Long templateId, @NotBlank String title, List<Long> assigneeIds, Long reviewerId, String deadline) {}
    public record SubmitReq(@NotNull Long taskId, String submitMode, String fileName, @NotNull Map<String, Object> data) {}
    public record BatchSubmitReq(@NotNull Long taskId, String submitMode, String fileName, @NotNull List<Map<String, Object>> records) {}
    public record AuditReq(boolean approve, String comment) {}

    @GetMapping("/templates")
    public Result<List<Map<String, Object>>> listTemplates() {
        return Result.ok(formService.listTemplates());
    }

    @GetMapping("/templates/{id}")
    public Result<Map<String, Object>> getTemplate(@PathVariable Long id) {
        return Result.ok(formService.getTemplate(id));
    }

    @PostMapping("/templates")
    public Result<Map<String, Long>> createTemplate(@Valid @RequestBody SaveTemplateReq req, @AuthenticationPrincipal AuthPrincipal user) {
        Long id = formService.createTemplate(req.name(), req.mode(), req.datasourceId(), req.targetTable(), req.schema(), user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/templates/{id}")
    public Result<Void> updateTemplate(@PathVariable Long id, @Valid @RequestBody SaveTemplateReq req) {
        formService.updateTemplate(id, req.name(), req.mode(), req.datasourceId(), req.targetTable(), req.schema());
        return Result.ok();
    }

    @PostMapping("/templates/from-datasource")
    public Result<Map<String, Object>> fromDatasource(@Valid @RequestBody FromDsReq req) {
        return Result.ok(formService.generateSchemaFromDatasource(req.datasourceId(), req.tableName()));
    }

    @GetMapping("/templates/{id}/export-excel")
    public ResponseEntity<byte[]> exportExcel(@PathVariable Long id) throws Exception {
        byte[] data = formService.exportExcel(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("template_" + id + ".xlsx", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(data);
    }

    @GetMapping("/templates/{id}/export-html")
    public ResponseEntity<byte[]> exportHtml(@PathVariable Long id) throws Exception {
        byte[] data = formService.exportHtml(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("offline_form_" + id + ".html", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.TEXT_HTML)
                .body(data);
    }

    @GetMapping("/tasks")
    public Result<List<Map<String, Object>>> listTasks() {
        return Result.ok(formService.listTasks());
    }

    @PostMapping("/tasks")
    public Result<Map<String, Long>> createTask(@Valid @RequestBody CreateTaskReq req, @AuthenticationPrincipal AuthPrincipal user) {
        Long id = formService.createTask(req.templateId(), req.title(), req.assigneeIds(), req.reviewerId(), req.deadline(), user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @PostMapping("/tasks/{id}/archive")
    public Result<Void> archiveTask(@PathVariable Long id) {
        formService.archiveTask(id);
        return Result.ok();
    }

    @PostMapping("/tasks/{id}/reopen")
    public Result<Void> reopenTask(@PathVariable Long id) {
        formService.reopenTask(id);
        return Result.ok();
    }

    @PostMapping("/submissions")
    public Result<Map<String, Object>> submit(@Valid @RequestBody SubmitReq req, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(formService.submit(req.taskId(), req.submitMode(), req.fileName(), req.data(), user != null ? user.userId() : 1L));
    }

    @PostMapping("/submissions/batch")
    public Result<Map<String, Object>> submitBatch(@Valid @RequestBody BatchSubmitReq req, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(formService.submitBatch(req.taskId(), req.submitMode(), req.fileName(), req.records(), user != null ? user.userId() : 1L));
    }

    @GetMapping("/submissions")
    public Result<List<Map<String, Object>>> listSubmissions(
            @RequestParam(required = false) Long taskId,
            @RequestParam(required = false) String auditStatus) {
        return Result.ok(formService.listSubmissions(taskId, auditStatus));
    }

    @GetMapping("/submissions/{id}")
    public Result<Map<String, Object>> getSubmission(@PathVariable Long id) {
        return Result.ok(formService.getSubmissionDetail(id));
    }

    @PostMapping("/submissions/{id}/audit")
    public Result<Map<String, Object>> audit(@PathVariable Long id, @RequestBody AuditReq req, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(formService.auditSubmission(id, req.approve(), req.comment(), user != null ? user.userId() : 1L));
    }

    @GetMapping("/submissions/{id}/import-progress")
    public Result<Map<String, Object>> importProgress(@PathVariable Long id) {
        return Result.ok(formService.getSubmissionImportProgress(id));
    }

    @PostMapping("/import")
    public Result<Map<String, Object>> importFile(
            @RequestParam Long templateId,
            @RequestParam(required = false) Long taskId,
            @RequestParam(defaultValue = "CLASSIFIED") String importMode,
            @RequestParam("file") MultipartFile file,
            @AuthenticationPrincipal AuthPrincipal user) throws Exception {
        return Result.ok(formService.importDataFile(templateId, taskId, importMode, file, user != null ? user.userId() : 1L));
    }

    @GetMapping("/import-jobs")
    public Result<List<Map<String, Object>>> importJobs(@RequestParam(required = false) Long taskId) {
        return Result.ok(formService.listImportJobs(taskId));
    }

    @GetMapping("/import-jobs/{id}/errors")
    public Result<List<Map<String, Object>>> importErrors(@PathVariable Long id, @RequestParam(required = false) String keyword) {
        return Result.ok(formService.listImportErrors(id, keyword));
    }

    @GetMapping("/import-jobs/{id}/errors/export")
    public ResponseEntity<byte[]> exportErrors(@PathVariable Long id) throws Exception {
        byte[] data = formService.exportImportErrors(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("import_errors_" + id + ".xlsx", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(data);
    }

    @GetMapping("/stats")
    public Result<Map<String, Object>> stats(@RequestParam(defaultValue = "day") String granularity) {
        return Result.ok(formService.stats(granularity));
    }
}
