package com.datacollect.ai.conversation;

import com.datacollect.ai.gateway.DeerFlowProjectClient;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import com.datacollect.datasource.FileResourceService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.*;

/**
 * 数据治理助手【项目】与【回收站】控制器（对齐 DeerFlow 原生 Projects 能力）。
 */
@RestController
@RequestMapping("/api/ai/v2")
public class AiProjectController {

    private static final long MAX_PLATFORM_IMPORT_BYTES = 50L * 1024 * 1024;

    private final DeerFlowProjectClient projectClient;
    private final ConversationService conversationService;
    private final FileResourceService fileResourceService;
    private final JdbcTemplate jdbc;

    public AiProjectController(
            DeerFlowProjectClient projectClient,
            ConversationService conversationService,
            FileResourceService fileResourceService,
            JdbcTemplate jdbc
    ) {
        this.projectClient = projectClient;
        this.conversationService = conversationService;
        this.fileResourceService = fileResourceService;
        this.jdbc = jdbc;
    }

    // ==================== 项目 CRUD & 配置 ====================

    @GetMapping("/projects/config")
    public Result<Map<String, Object>> getConfig(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(projectClient.getConfig(requireUser(user)));
    }

    @GetMapping("/projects")
    public Result<Map<String, Object>> listProjects(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestParam(required = false) String status
    ) {
        return Result.ok(projectClient.listProjects(requireUser(user), status));
    }

    @PostMapping("/projects")
    public ResponseEntity<Result<Map<String, Object>>> createProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        Map<String, Object> payload = new LinkedHashMap<>();
        String name = strOrNull(body.get("name"));
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "项目名称不能为空");
        }
        payload.put("name", name.trim());
        payload.put("instructions", body.get("instructions") == null ? "" : String.valueOf(body.get("instructions")));
        if (body.get("presentation") instanceof Map<?, ?> pres) {
            payload.put("presentation", pres);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.ok(projectClient.createProject(ownerId, payload)));
    }

    @GetMapping("/projects/{projectId}")
    public Result<Map<String, Object>> getProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId
    ) {
        return Result.ok(projectClient.getProject(requireUser(user), projectId));
    }

    @PatchMapping("/projects/{projectId}")
    public Result<Map<String, Object>> patchProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (body.containsKey("name") && body.get("name") != null) {
            payload.put("name", String.valueOf(body.get("name")).trim());
        }
        if (body.containsKey("instructions") && body.get("instructions") != null) {
            payload.put("instructions", String.valueOf(body.get("instructions")));
        }
        if (body.containsKey("expectedInstructions") && body.get("expectedInstructions") != null) {
            payload.put("expected_instructions", String.valueOf(body.get("expectedInstructions")));
        } else if (body.containsKey("expected_instructions") && body.get("expected_instructions") != null) {
            payload.put("expected_instructions", String.valueOf(body.get("expected_instructions")));
        }
        if (body.get("presentation") instanceof Map<?, ?> pres) {
            payload.put("presentation", pres);
        }
        return Result.ok(projectClient.patchProject(ownerId, projectId, payload));
    }

    @PostMapping("/projects/{projectId}/archive")
    public Result<Map<String, Object>> archiveProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId
    ) {
        return Result.ok(projectClient.archiveProject(requireUser(user), projectId));
    }

    @PostMapping("/projects/{projectId}/restore")
    public Result<Map<String, Object>> restoreProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId
    ) {
        return Result.ok(projectClient.restoreProject(requireUser(user), projectId));
    }

    @DeleteMapping("/projects/{projectId}")
    public Result<Void> deleteProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId
    ) {
        projectClient.deleteProject(requireUser(user), projectId);
        conversationService.detachConversationsByProject(projectId);
        return Result.ok();
    }

    // ==================== 项目会话 ====================

    @GetMapping("/projects/{projectId}/conversations")
    public Result<Map<String, Object>> listProjectConversations(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Boolean archived,
            @RequestParam(defaultValue = "100") int limit
    ) {
        return Result.ok(conversationService.listConversations(
                requireUser(user), query, cursor, archived, projectId, false, limit
        ));
    }

    // ==================== 项目记忆与规则变更审核 ====================

    @GetMapping("/projects/{projectId}/memory")
    public Result<Map<String, Object>> getProjectMemory(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestParam(required = false) Integer rulesLimit,
            @RequestParam(required = false) Integer rulesOffset
    ) {
        return Result.ok(projectClient.getProjectMemory(requireUser(user), projectId, rulesLimit, rulesOffset));
    }

    @PatchMapping("/projects/{projectId}/memory")
    public Result<Map<String, Object>> patchProjectMemory(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestBody Map<String, Object> body
    ) {
        if (body == null || !(body.get("enabled") instanceof Boolean enabled)) {
            throw new BusinessException(400, "缺少必填参数: enabled");
        }
        return Result.ok(projectClient.patchProjectMemory(requireUser(user), projectId, enabled));
    }

    @DeleteMapping("/projects/{projectId}/memory/{factId}")
    public Result<Map<String, Object>> deleteProjectMemoryFact(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String factId
    ) {
        return Result.ok(projectClient.deleteProjectMemoryFact(requireUser(user), projectId, factId));
    }

    @PostMapping("/projects/{projectId}/memory/{factId}/promote")
    public Result<Map<String, Object>> promoteProjectMemoryFact(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String factId,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String expected = body == null ? "" : strOrEmpty(
                body.containsKey("expectedInstructions") ? body.get("expectedInstructions") : body.get("expected_instructions")
        );
        return Result.ok(projectClient.promoteProjectMemoryFact(requireUser(user), projectId, factId, expected));
    }

    @PutMapping("/projects/{projectId}/memory/{factId}/lifecycle")
    public Result<Map<String, Object>> updateProjectRuleLifecycle(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String factId,
            @RequestBody Map<String, Object> body
    ) {
        return Result.ok(projectClient.updateProjectRuleLifecycle(requireUser(user), projectId, factId, body));
    }

    @DeleteMapping("/projects/{projectId}/memory/rule-proposals/{proposalId}")
    public Result<Void> ignoreProjectRuleProposal(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String proposalId
    ) {
        projectClient.ignoreProjectRuleProposal(requireUser(user), projectId, proposalId);
        return Result.ok();
    }

    // ==================== 项目文档架与会话文件 ====================

    @GetMapping("/projects/{projectId}/documents")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> listDocuments(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        Map<String, Object> raw = projectClient.listDocuments(requireUser(user), projectId, limit, offset);
        Object docsObj = raw.get("documents");
        if (docsObj instanceof List<?> rawDocs && !rawDocs.isEmpty()) {
            Map<String, String> folderByDoc = loadDocumentFolders(projectId);
            if (!folderByDoc.isEmpty()) {
                List<Map<String, Object>> enriched = new ArrayList<>();
                for (Object item : rawDocs) {
                    if (!(item instanceof Map<?, ?> dm)) continue;
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) dm);
                    String docId = dm.get("id") == null ? "" : String.valueOf(dm.get("id"));
                    if (folderByDoc.containsKey(docId)) {
                        copy.put("folder_path", folderByDoc.get(docId));
                    }
                    enriched.add(copy);
                }
                raw = new LinkedHashMap<>(raw);
                raw.put("documents", enriched);
            }
        }
        return Result.ok(raw);
    }

    @PostMapping(value = "/projects/{projectId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Result<Map<String, Object>>> uploadDocument(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String name
    ) {
        Long ownerId = requireUser(user);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "上传文件不能为空");
        }
        try {
            Map<String, Object> res = projectClient.uploadDocument(
                    ownerId, projectId, file.getOriginalFilename(), file.getContentType(), file.getBytes(), name
            );
            boolean dedup = Boolean.TRUE.equals(res.get("deduplicated"));
            return ResponseEntity.status(dedup ? HttpStatus.OK : HttpStatus.CREATED).body(Result.ok(res));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(400, "读取上传文件失败");
        }
    }

    @PostMapping("/projects/{projectId}/documents/from-thread")
    public ResponseEntity<Result<Map<String, Object>>> saveDocumentFromThread(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String convIdRaw = strOrNull(body.get("conversationId"));
        String threadId = strOrNull(body.get("thread_id"));
        if (convIdRaw != null && !convIdRaw.isBlank()) {
            UUID convId = parseUuid(convIdRaw, "conversationId");
            threadId = conversationService.findOwnedThreadId(ownerId, convId);
        }
        if (threadId == null || threadId.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: conversationId");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("thread_id", threadId);
        payload.put("kind", strOrNull(body.get("kind")));
        payload.put("name", strOrNull(body.get("name")));
        String shelfName = strOrNull(body.containsKey("shelfName") ? body.get("shelfName") : body.get("shelf_name"));
        if (shelfName != null && !shelfName.isBlank()) {
            payload.put("shelf_name", shelfName.trim());
        }
        Map<String, Object> res = projectClient.saveDocumentFromThread(ownerId, projectId, payload);
        boolean dedup = Boolean.TRUE.equals(res.get("deduplicated"));
        return ResponseEntity.status(dedup ? HttpStatus.OK : HttpStatus.CREATED).body(Result.ok(res));
    }

    @PostMapping("/projects/{projectId}/documents/from-platform-file")
    public ResponseEntity<Result<Map<String, Object>>> importFromPlatformFile(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        long fileId = resolveFileId(body);
        Map<String, Object> record = fileResourceService.getById(fileId);
        Object createdBy = record.get("created_by");
        if (createdBy instanceof Number n && !user.isAdmin() && n.longValue() != ownerId) {
            throw new BusinessException(403, "无权导入他人的平台文件资源");
        }
        long sizeBytes = record.get("size_bytes") instanceof Number n ? n.longValue() : 0L;
        if (sizeBytes > MAX_PLATFORM_IMPORT_BYTES) {
            throw new BusinessException(413, "文件大小超过 50MB 限制");
        }
        String fileName = String.valueOf(record.getOrDefault("name", "file-" + fileId));
        String mime = record.get("mime_type") == null ? "application/octet-stream" : String.valueOf(record.get("mime_type"));
        String explicitName = strOrNull(body.get("name"));

        try (InputStream in = fileResourceService.openStream(record)) {
            byte[] bytes = in.readAllBytes();
            if (bytes.length > MAX_PLATFORM_IMPORT_BYTES) {
                throw new BusinessException(413, "文件大小超过 50MB 限制");
            }
            Map<String, Object> res = projectClient.uploadDocument(ownerId, projectId, fileName, mime, bytes, explicitName);
            String folderPath = normalizeFolderPath(record.get("folder_path"));
            recordDocumentOrigin(projectId, res, fileId, folderPath);
            boolean dedup = Boolean.TRUE.equals(res.get("deduplicated"));
            return ResponseEntity.status(dedup ? HttpStatus.OK : HttpStatus.CREATED).body(Result.ok(res));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(502, "从平台文件中心读取文件失败");
        }
    }

    @PostMapping("/projects/{projectId}/documents/from-platform-folder")
    public Result<Map<String, Object>> importFromPlatformFolder(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String folderPath = normalizeFolderPath(body == null ? "/" : body.get("folderPath"));
        boolean recursive = body == null || !Boolean.FALSE.equals(body.get("recursive"));

        List<Map<String, Object>> files;
        if (recursive) {
            files = jdbc.queryForList(
                    "SELECT * FROM ds_file_resource WHERE starts_with(rtrim(coalesce(folder_path, '/'), '/') || '/', ?) ORDER BY folder_path ASC, id ASC LIMIT 100",
                    folderPath
            );
        } else {
            files = fileResourceService.list(null, null, folderPath);
        }
        int imported = 0;
        int deduplicated = 0;
        int skipped = 0;
        for (Map<String, Object> record : files) {
            Object createdBy = record.get("created_by");
            if (createdBy instanceof Number n && !user.isAdmin() && n.longValue() != ownerId) {
                skipped++;
                continue;
            }
            long sizeBytes = record.get("size_bytes") instanceof Number n ? n.longValue() : 0L;
            if (sizeBytes <= 0 || sizeBytes > MAX_PLATFORM_IMPORT_BYTES) {
                skipped++;
                continue;
            }
            long fid = ((Number) record.get("id")).longValue();
            String fileName = String.valueOf(record.getOrDefault("name", "file-" + fid));
            String mime = record.get("mime_type") == null ? "application/octet-stream" : String.valueOf(record.get("mime_type"));
            String itemFolder = normalizeFolderPath(record.get("folder_path"));
            try (InputStream in = fileResourceService.openStream(record)) {
                byte[] bytes = in.readAllBytes();
                if (bytes.length == 0 || bytes.length > MAX_PLATFORM_IMPORT_BYTES) {
                    skipped++;
                    continue;
                }
                Map<String, Object> res = projectClient.uploadDocument(ownerId, projectId, fileName, mime, bytes, null);
                recordDocumentOrigin(projectId, res, fid, itemFolder);
                if (Boolean.TRUE.equals(res.get("deduplicated"))) deduplicated++;
                else imported++;
            } catch (Exception e) {
                skipped++;
            }
        }
        return Result.ok(Map.of(
                "folderPath", folderPath,
                "imported", imported,
                "deduplicated", deduplicated,
                "skipped", skipped,
                "total", files.size()
        ));
    }

    @PostMapping("/projects/{projectId}/documents/{documentId}/attach")
    public Result<Map<String, Object>> attachDocumentToConversation(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String documentId,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        UUID convId = parseUuid(strOrNull(body.get("conversationId")), "conversationId");
        String threadId = conversationService.findOwnedThreadId(ownerId, convId);
        return Result.ok(projectClient.attachDocumentToThread(ownerId, projectId, documentId, threadId));
    }

    @GetMapping("/projects/{projectId}/documents/{documentId}/content")
    public ResponseEntity<byte[]> downloadDocumentContent(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String documentId,
            @RequestParam(defaultValue = "false") boolean download
    ) {
        DeerFlowProjectClient.BinaryPayload payload =
                projectClient.downloadDocumentContent(requireUser(user), projectId, documentId, download);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, payload.contentType())
                .header(HttpHeaders.CONTENT_DISPOSITION, payload.contentDisposition())
                .body(payload.bytes());
    }

    @DeleteMapping("/projects/{projectId}/documents/{documentId}")
    public Result<Void> deleteDocument(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @PathVariable String documentId
    ) {
        projectClient.deleteDocument(requireUser(user), projectId, documentId);
        return Result.ok();
    }

    @GetMapping("/projects/{projectId}/thread-files")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> listThreadFiles(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String projectId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "20") int threadLimit,
            @RequestParam(defaultValue = "50") int fileLimit
    ) {
        Long ownerId = requireUser(user);
        Map<String, Object> raw = projectClient.listThreadFiles(ownerId, projectId, offset, threadLimit, fileLimit);
        Object groupsObj = raw.get("groups");
        if (groupsObj instanceof List<?> rawGroups && !rawGroups.isEmpty()) {
            List<String> threadIds = new ArrayList<>();
            for (Object g : rawGroups) {
                if (g instanceof Map<?, ?> gm && gm.get("thread_id") != null) {
                    threadIds.add(String.valueOf(gm.get("thread_id")));
                }
            }
            Map<String, Map<String, Object>> mapped = conversationService.mapThreadIdsToConversations(ownerId, threadIds);
            List<Map<String, Object>> enriched = new ArrayList<>();
            for (Object g : rawGroups) {
                if (!(g instanceof Map<?, ?> gm)) continue;
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) gm);
                String tid = gm.get("thread_id") == null ? "" : String.valueOf(gm.get("thread_id"));
                Map<String, Object> convInfo = mapped.get(tid);
                if (convInfo != null) {
                    copy.put("conversationId", convInfo.get("conversationId"));
                    copy.put("conversationTitle", convInfo.get("title"));
                }
                enriched.add(copy);
            }
            raw = new LinkedHashMap<>(raw);
            raw.put("groups", enriched);
        }
        return Result.ok(raw);
    }

    // ==================== 回收站 ====================

    @GetMapping("/trash/documents")
    public Result<Map<String, Object>> listTrashDocuments(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        return Result.ok(projectClient.listTrashDocuments(requireUser(user), limit, offset));
    }

    @PostMapping("/trash/documents/{documentId}/restore")
    public Result<Map<String, Object>> restoreTrashDocument(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String documentId,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String targetProjectId = body == null ? null : strOrNull(
                body.containsKey("projectId") ? body.get("projectId") : body.get("project_id")
        );
        return Result.ok(projectClient.restoreTrashDocument(requireUser(user), documentId, targetProjectId));
    }

    @PostMapping("/trash/documents/{documentId}/purge")
    public Result<Void> purgeTrashDocument(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String documentId
    ) {
        projectClient.purgeTrashDocument(requireUser(user), documentId);
        return Result.ok();
    }

    @PostMapping("/trash/purge")
    public Result<Map<String, Object>> purgeAllTrash(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(projectClient.purgeAllTrash(requireUser(user)));
    }

    // ==================== 辅助方法 ====================

    private static Long requireUser(AuthPrincipal user) {
        if (user == null || user.userId() == null) {
            throw new BusinessException(401, "未登录或令牌已过期");
        }
        return user.userId();
    }

    private static UUID parseUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: " + field);
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "无效的 " + field);
        }
    }

    private static long resolveFileId(Map<String, Object> body) {
        if (body == null) throw new BusinessException(400, "缺少必填参数: fileId 或 resourceRef");
        if (body.get("fileId") instanceof Number n) return n.longValue();
        String ref = strOrNull(body.get("resourceRef"));
        if (ref == null || ref.isBlank()) ref = strOrNull(body.get("fileId"));
        if (ref == null || ref.isBlank()) throw new BusinessException(400, "缺少必填参数: fileId 或 resourceRef");
        String clean = ref.startsWith("file:") ? ref.substring(5).trim() : ref.trim();
        try {
            return Long.parseLong(clean);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "无效的文件编号: " + ref);
        }
    }

    private static String strOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String normalizeFolderPath(Object raw) {
        String s = raw == null ? "/" : String.valueOf(raw).trim().replace('\\', '/');
        if (s.isEmpty() || "/".equals(s)) return "/";
        if (!s.startsWith("/")) s = "/" + s;
        if (!s.endsWith("/")) s = s + "/";
        return s.replaceAll("/+", "/");
    }

    @SuppressWarnings("unchecked")
    private void recordDocumentOrigin(String projectId, Map<String, Object> uploadRes, long fileId, String folderPath) {
        if (uploadRes == null) return;
        Object docObj = uploadRes.get("document");
        if (docObj instanceof Map<?, ?> dm && dm.get("id") != null) {
            String docId = String.valueOf(dm.get("id"));
            jdbc.update(
                    "INSERT INTO ai_project_document_origin (project_id, document_id, source_file_id, folder_path) " +
                    "VALUES (?, ?, ?, ?) ON CONFLICT (project_id, document_id) DO UPDATE SET folder_path = EXCLUDED.folder_path, source_file_id = EXCLUDED.source_file_id",
                    projectId, docId, fileId, folderPath
            );
            ((Map<String, Object>) dm).put("folder_path", folderPath);
        }
    }

    private Map<String, String> loadDocumentFolders(String projectId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT document_id, folder_path FROM ai_project_document_origin WHERE project_id = ?",
                projectId
        );
        Map<String, String> map = new HashMap<>();
        for (Map<String, Object> r : rows) {
            if (r.get("document_id") != null && r.get("folder_path") != null) {
                map.put(String.valueOf(r.get("document_id")), String.valueOf(r.get("folder_path")));
            }
        }
        return map;
    }
}
