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
            @RequestParam(required = false) String keyword) {
        return Result.ok(fileService.list(fileType, keyword));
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
                .contentType(MediaType.parseMediaType(mime != null ? mime : MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .body(new InputStreamResource(is));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        fileService.delete(id);
        return Result.ok();
    }
}
