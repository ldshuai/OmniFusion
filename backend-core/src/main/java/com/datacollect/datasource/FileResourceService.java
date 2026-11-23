package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import io.minio.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.*;

@Service
public class FileResourceService {
    private final MinioClient minioClient;
    private final JdbcTemplate jdbc;
    private final String defaultBucket;

    public FileResourceService(
            MinioClient minioClient,
            JdbcTemplate jdbc,
            @Value("${dc.minio.default-bucket:datacollect-files}") String defaultBucket) {
        this.minioClient = minioClient;
        this.jdbc = jdbc;
        this.defaultBucket = defaultBucket;
    }

    private void ensureBucket() {
        try {
            boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(defaultBucket).build());
            if (!exists) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(defaultBucket).build());
            }
        } catch (Exception e) {
            throw new BusinessException("初始化对象存储桶失败: " + e.getMessage());
        }
    }

    public Map<String, Object> upload(MultipartFile file, String folderPath, Long userId) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException("上传文件不能为空");
        }
        ensureBucket();
        String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "unnamed";
        String fileType = detectFileType(originalName, file.getContentType());
        String folder = (folderPath == null || folderPath.isBlank()) ? "/" : folderPath;
        String objectKey = LocalDate.now() + "/" + UUID.randomUUID() + "_" + originalName;
        String mime = file.getContentType() != null ? file.getContentType() : "application/octet-stream";

        try (InputStream is = file.getInputStream()) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(defaultBucket)
                    .object(objectKey)
                    .stream(is, file.getSize(), -1)
                    .contentType(mime)
                    .build());
        } catch (Exception e) {
            throw new BusinessException("文件上传 MinIO 失败: " + e.getMessage());
        }

        Long id = jdbc.queryForObject(
                "INSERT INTO ds_file_resource (name, file_type, mime_type, size_bytes, bucket, object_key, folder_path, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, originalName, fileType, mime, file.getSize(), defaultBucket, objectKey, folder, userId);
        return getById(id);
    }

    public List<Map<String, Object>> list(String fileType, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT * FROM ds_file_resource WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (fileType != null && !fileType.isBlank() && !"ALL".equalsIgnoreCase(fileType)) {
            sql.append(" AND file_type = ?");
            args.add(fileType.toUpperCase());
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND LOWER(name) LIKE ?");
            args.add("%" + keyword.toLowerCase() + "%");
        }
        sql.append(" ORDER BY created_at DESC LIMIT 200");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_file_resource WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(404, "文件资源不存在: " + id);
        }
        return rows.get(0);
    }

    public InputStream openStream(Map<String, Object> record) {
        try {
            return minioClient.getObject(GetObjectArgs.builder()
                    .bucket((String) record.get("bucket"))
                    .object((String) record.get("object_key"))
                    .build());
        } catch (Exception e) {
            throw new BusinessException("读取文件流失败: " + e.getMessage());
        }
    }

    public void delete(Long id) {
        Map<String, Object> rec = getById(id);
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket((String) rec.get("bucket"))
                    .object((String) rec.get("object_key"))
                    .build());
        } catch (Exception ignored) {
        }
        jdbc.update("DELETE FROM ds_file_resource WHERE id = ?", id);
    }

    private String detectFileType(String filename, String mime) {
        String lower = filename.toLowerCase();
        if (lower.endsWith(".csv")) return "CSV";
        if (lower.endsWith(".xlsx") || lower.endsWith(".xls")) return "EXCEL";
        if (lower.endsWith(".json")) return "JSON";
        if (lower.endsWith(".mp4") || lower.endsWith(".avi") || lower.endsWith(".mov") || lower.endsWith(".webm")) return "VIDEO";
        if (lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".flac") || lower.endsWith(".ogg")) return "AUDIO";
        if (lower.endsWith(".doc") || lower.endsWith(".docx") || lower.endsWith(".pdf") || lower.endsWith(".txt") || lower.endsWith(".md")) return "DOC";
        if (mime != null) {
            if (mime.startsWith("video/")) return "VIDEO";
            if (mime.startsWith("audio/")) return "AUDIO";
            if (mime.startsWith("image/")) return "IMAGE";
        }
        return "OTHER";
    }
}
