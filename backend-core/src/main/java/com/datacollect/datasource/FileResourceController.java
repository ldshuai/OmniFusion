package com.datacollect.datasource;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
public class FileResourceController {
    private final FileResourceService fileService;

    public FileResourceController(FileResourceService fileService) {
        this.fileService = fileService;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(
            @RequestParam(required = false) String fileType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String folderPath) {
        return Result.ok(fileService.list(fileType, keyword, folderPath));
    }

    @GetMapping("/folders")
    public Result<List<String>> folders(@RequestParam(defaultValue = "/") String folderPath) {
        return Result.ok(fileService.folders(folderPath));
    }

    public record CreateFolderRequest(String parentPath, String folderName) {}

    @PostMapping("/folders")
    public Result<Map<String, Object>> createFolder(@RequestBody CreateFolderRequest request) {
        return Result.ok(fileService.createFolder(
                request != null ? request.parentPath() : "/",
                request != null ? request.folderName() : null));
    }

    @DeleteMapping("/folders")
    public Result<Void> deleteFolder(@RequestParam String folderPath) {
        fileService.deleteFolder(folderPath);
        return Result.ok();
    }

    public record ExtractRequest(String folderPath, String folderName) {}
    public record RegisterLocalRequest(String localPath, String displayName, String folderPath) {}

    @PostMapping("/register-local")
    public Result<Map<String, Object>> registerLocal(
            @RequestBody RegisterLocalRequest request,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(fileService.registerLocalFile(
                request.localPath(), request.displayName(), request.folderPath(),
                user != null ? user.userId() : null));
    }

    @PostMapping("/{id}/extract")
    public Result<Map<String, Object>> extract(@PathVariable Long id, @RequestBody ExtractRequest request,
                                               @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(fileService.extract(id, request.folderPath(), request.folderName(), user.userId()));
    }

    @PostMapping("/upload")
    public Result<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "folderPath", defaultValue = "/") String folderPath,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(fileService.upload(file, folderPath, user != null ? user.userId() : null));
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<InputStreamResource> download(@PathVariable Long id) {
        Map<String, Object> rec = fileService.getById(id);
        InputStream is = fileService.openStream(rec);
        String name = (String) rec.get("name");
        String mime = (String) rec.get("mime_type");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(mime != null ? mime : MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .body(new InputStreamResource(is));
    }

    @GetMapping("/{id}/preview")
    public ResponseEntity<InputStreamResource> preview(@PathVariable Long id) {
        Map<String, Object> rec = fileService.getById(id);
        InputStream is = fileService.openStream(rec);
        String mime = (String) rec.get("mime_type");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename((String) rec.get("name"), StandardCharsets.UTF_8).build().toString())
                .header("Content-Security-Policy", "sandbox")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(mime != null ? mime : MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .body(new InputStreamResource(is));
    }

    @GetMapping("/{id}/tiles/{*path}")
    public ResponseEntity<InputStreamResource> tiles(@PathVariable Long id, @PathVariable String path) {
        Map<String, Object> record = fileService.tilesResource(id, path);
        return ResponseEntity.ok()
                .header("Content-Security-Policy", "sandbox")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .contentType(MediaType.parseMediaType((String) record.get("mime_type")))
                .body(new InputStreamResource(fileService.openStream(record)));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        fileService.delete(id);
        return Result.ok();
    }
}
