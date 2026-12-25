package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import io.minio.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.ZipFile;

@Service
public class FileResourceService {
    private static final long MULTIPART_PART_SIZE = 16L * 1024 * 1024;
    private final MinioClient minioClient;
    private final JdbcTemplate jdbc;
    private final String defaultBucket;
    private final TransactionTemplate transactions;
    private final Path localImportRoot;

    public FileResourceService(
            MinioClient minioClient,
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            @Value("${dc.minio.default-bucket:datacollect-files}") String defaultBucket,
            @Value("${dc.files.local-import-root:/mnt/place-originals}") String localImportRoot) {
        this.minioClient = minioClient;
        this.jdbc = jdbc;
        this.defaultBucket = defaultBucket;
        this.transactions = transactions;
        this.localImportRoot = Path.of(localImportRoot).toAbsolutePath().normalize();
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
        String rawName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "unnamed";
        int lastSep = Math.max(rawName.lastIndexOf('/'), rawName.lastIndexOf('\\'));
        String originalName = lastSep >= 0 ? rawName.substring(lastSep + 1) : rawName;
        if (originalName.isBlank()) originalName = "unnamed";
        String fileType = detectFileType(originalName, file.getContentType());
        String folder = folderPath(folderPath);
        if (!"/".equals(folder)) {
            jdbc.update("INSERT INTO ds_file_folder(path) VALUES (?) ON CONFLICT DO NOTHING", folder);
        }
        String objectKey = LocalDate.now() + "/" + UUID.randomUUID() + "_" + originalName;
        String mime = file.getContentType() != null ? file.getContentType() : "application/octet-stream";

        try (InputStream is = file.getInputStream()) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(defaultBucket)
                    .object(objectKey)
                    .stream(is, file.getSize(), MULTIPART_PART_SIZE)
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

    public Map<String, Object> registerLocalFile(String localPath, String displayName, String folderPath, Long userId) {
        if (localPath == null || localPath.isBlank()) {
            throw new BusinessException("本地文件路径不能为空");
        }
        String normalizedRel = localPath.trim().replaceFirst("^/+", "");
        Path resolved = localImportRoot.resolve(normalizedRel).toAbsolutePath().normalize();
        if (!resolved.startsWith(localImportRoot)) {
            throw new BusinessException("禁止访问导入根目录以外的路径");
        }
        if (!Files.isRegularFile(resolved)) {
            throw new BusinessException("本地文件不存在或不可读: " + normalizedRel);
        }
        ensureBucket();
        String finalName = (displayName != null && !displayName.isBlank())
                ? displayName.trim()
                : resolved.getFileName().toString();
        if (finalName.contains("/") || finalName.contains("\\")) {
            throw new BusinessException("文件名不能包含路径分隔符");
        }
        String folder = folderPath(folderPath);
        String mime = contentType(finalName);
        String fileType = detectFileType(finalName, mime);
        String objectKey = LocalDate.now() + "/" + UUID.randomUUID() + "_" + finalName;
        long size;
        try {
            size = Files.size(resolved);
            try (InputStream is = Files.newInputStream(resolved)) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(defaultBucket)
                        .object(objectKey)
                        .stream(is, size, MULTIPART_PART_SIZE)
                        .contentType(mime)
                        .build());
            }
        } catch (Exception e) {
            throw new BusinessException("本地大文件流式入桶失败: " + e.getMessage());
        }
        Long id = jdbc.queryForObject(
                "INSERT INTO ds_file_resource (name, file_type, mime_type, size_bytes, bucket, object_key, folder_path, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, finalName, fileType, mime, size, defaultBucket, objectKey, folder, userId);
        return getById(id);
    }

    public List<Map<String, Object>> list(String fileType, String keyword) {
        return list(fileType, keyword, null);
    }

    public List<Map<String, Object>> list(String fileType, String keyword, String folder) {
        StringBuilder sql = new StringBuilder("SELECT * FROM ds_file_resource WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if ("GIS".equalsIgnoreCase(fileType)) {
            sql.append(" AND (lower(name) LIKE '%.glb' OR lower(name) LIKE '%.geojson' OR (archive_root IS NOT NULL AND lower(name) = 'tileset.json'))");
        } else if (fileType != null && !fileType.isBlank() && !"ALL".equalsIgnoreCase(fileType)) {
            sql.append(" AND file_type = ?");
            args.add(fileType.toUpperCase());
        }
        if (folder != null) {
            sql.append(" AND (rtrim(coalesce(folder_path, '/'), '/') || '/') = ?");
            args.add(folderPath(folder));
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND LOWER(name) LIKE ?");
            args.add("%" + keyword.toLowerCase() + "%");
        }
        sql.append(" ORDER BY created_at DESC, id DESC");
        if (folder == null) sql.append(" LIMIT 200");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public List<String> folders(String current) {
        String parent = folderPath(current);
        return jdbc.queryForList("""
                SELECT DISTINCT split_part(substring(path from length(?) + 1), '/', 1) AS name
                FROM (
                  SELECT path FROM ds_file_folder
                  UNION SELECT rtrim(coalesce(folder_path, '/'), '/') || '/' FROM ds_file_resource
                ) folders
                WHERE starts_with(path, ?) AND path <> ? ORDER BY name
                """, String.class, parent, parent, parent);
    }

    public Map<String, Object> createFolder(String parentPath, String folderName) {
        if (folderName == null || folderName.isBlank()) {
            throw new BusinessException(400, "文件夹名称不能为空。");
        }
        String cleanName = folderName.strip();
        if (cleanName.contains("/") || cleanName.contains("\\")) {
            throw new BusinessException(400, "文件夹名称不能包含斜杠。");
        }
        validateRelativePath(cleanName);
        String parent = folderPath(parentPath);
        String target = parent + cleanName + "/";
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT 1 FROM pg_advisory_xact_lock(864112026)", Integer.class);
            if (folders(parent).contains(cleanName) || Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM ds_file_resource WHERE name=? AND (rtrim(coalesce(folder_path, '/'), '/') || '/')=?)",
                    Boolean.class, cleanName, parent))) {
                throw new BusinessException(409, "当前目录下已有同名文件或目录，请修改文件夹名称。");
            }
            jdbc.update("INSERT INTO ds_file_folder(path) VALUES (?) ON CONFLICT DO NOTHING", target);
            return Map.of("folderPath", target, "name", cleanName);
        });
    }

    public Map<String, Object> extract(Long id, String destination, String folderName, Long userId) {
        Map<String,Object> source = getById(id);
        String name = (String) source.get("name");
        if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) throw new BusinessException("请选择 ZIP 压缩包。");
        String outputName = folderName == null ? name.substring(0, name.length() - 4) : folderName.strip();
        if (outputName.contains("/")) throw new BusinessException("子目录名称不能包含斜杠。");
        validateRelativePath(outputName);
        String parent = folderPath(destination);
        String target = parent + outputName + "/";
        List<String> written = new ArrayList<>();
        Path temporary = null;
        try {
            temporary = Files.createTempFile("dc-file-archive-", ".zip");
            try (InputStream input = openStream(source)) {
                Files.copy(input, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            try (ZipFile zip = new ZipFile(temporary.toFile())) {
                List<? extends java.util.zip.ZipEntry> entries = Collections.list(zip.entries());
                Set<String> paths = new HashSet<>();
                Set<String> files = new HashSet<>();
                for (var entry : entries) {
                    String path = entry.isDirectory() ? entry.getName().replaceFirst("/$", "") : entry.getName();
                    validateRelativePath(path);
                    if (!paths.add(path)) throw new BusinessException("ZIP 包中有重复路径：" + path);
                    if (!entry.isDirectory()) files.add(path);
                }
                for (String path : paths) {
                    for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
                        if (files.contains(path.substring(0, slash))) throw new BusinessException("ZIP 包中的目录和文件重名。");
                    }
                }
                return transactions.execute(status -> {
                    jdbc.queryForObject("SELECT 1 FROM pg_advisory_xact_lock(864112026)", Integer.class);
                    if (folders(parent).contains(outputName) || Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT EXISTS(SELECT 1 FROM ds_file_resource WHERE name=? AND (rtrim(coalesce(folder_path, '/'), '/') || '/')=?)",
                            Boolean.class, outputName, parent))) {
                        throw new BusinessException(409, "当前目录下已有同名文件或目录，请修改子目录名称。");
                    }
                    jdbc.update("INSERT INTO ds_file_folder(path) VALUES (?)", target);
                    for (var entry : entries) {
                        String path = entry.getName();
                        if (entry.isDirectory()) {
                            jdbc.update("INSERT INTO ds_file_folder(path) VALUES (?)", target + path);
                            continue;
                        }
                        int slash = path.lastIndexOf('/');
                        String member = path.substring(slash + 1);
                        String folder = target + path.substring(0, slash + 1);
                        String mime = contentType(member);
                        String key = "extracted/" + UUID.randomUUID();
                        written.add(key);
                        try (InputStream input = zip.getInputStream(entry)) {
                            minioClient.putObject(PutObjectArgs.builder().bucket(defaultBucket).object(key)
                                    .stream(input, entry.getSize(), -1).contentType(mime).build());
                        } catch (Exception e) {
                            throw new BusinessException("无法解压文件：" + path);
                        }
                        jdbc.update("""
                                INSERT INTO ds_file_resource
                                    (name, file_type, mime_type, size_bytes, bucket, object_key, folder_path, created_by, archive_root)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """, member, detectFileType(member, mime), mime, entry.getSize(), defaultBucket, key, folder, userId, target);
                    }
                    return Map.of("folderPath", target, "fileCount", files.size());
                });
            }
        } catch (Exception e) {
            for (String key : written) {
                try { removeObject(defaultBucket, key); } catch (BusinessException ignored) { }
            }
            if (e instanceof BusinessException problem) throw problem;
            throw new BusinessException("无法读取 ZIP 压缩包。");
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (java.io.IOException ignored) { }
            }
        }
    }

    public Map<String, Object> tilesResource(Long id, String path) {
        Map<String,Object> entry = getById(id);
        String root = (String) entry.get("archive_root");
        if (root == null || !"tileset.json".equalsIgnoreCase((String) entry.get("name"))) {
            throw new BusinessException(404, "找不到三维瓦片入口。");
        }
        String relative = path.startsWith("/") ? path.substring(1) : path;
        validateRelativePath(relative);
        int slash = relative.lastIndexOf('/');
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT * FROM ds_file_resource WHERE archive_root = ? AND folder_path = ? AND name = ?
                """, root, root + relative.substring(0, slash + 1), relative.substring(slash + 1));
        if (rows.isEmpty()) throw new BusinessException(404, "解压目录中缺少文件：" + relative);
        return rows.get(0);
    }

    public void deleteFolder(String folder) {
        String path = folderPath(folder);
        if (path.equals("/")) throw new BusinessException("根目录不能删除。");
        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT 1 FROM pg_advisory_xact_lock(864112026)", Integer.class);
            List<Map<String,Object>> files = jdbc.queryForList("""
                    SELECT * FROM ds_file_resource WHERE starts_with(rtrim(coalesce(folder_path, '/'), '/') || '/', ?)
                    """, path);
            for (Map<String,Object> record : files) {
                removeObject((String) record.get("bucket"), (String) record.get("object_key"));
                jdbc.update("DELETE FROM ds_file_resource WHERE id = ?", record.get("id"));
            }
            jdbc.update("DELETE FROM ds_file_folder WHERE starts_with(path, ?)", path);
        });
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
        removeObject((String) rec.get("bucket"), (String) rec.get("object_key"));
        jdbc.update("DELETE FROM ds_file_resource WHERE id = ?", id);
    }

    private void removeObject(String bucket, String key) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (Exception e) {
            throw new BusinessException("无法从对象存储删除文件。");
        }
    }

    public static String folderPath(String folder) {
        if (folder == null || folder.isBlank() || folder.equals("/")) return "/";
        String relative = folder.replaceFirst("^/", "").replaceFirst("/$", "");
        validateRelativePath(relative);
        return "/" + relative + "/";
    }

    private static void validateRelativePath(String path) {
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.contains("\\") || part.contains(":")
                    || part.codePoints().anyMatch(Character::isISOControl)) {
                throw new BusinessException("文件或目录路径无效。");
            }
        }
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".geojson")) return "application/geo+json";
        if (lower.endsWith(".glb")) return "model/gltf-binary";
        if (lower.endsWith(".gltf")) return "model/gltf+json";
        if (lower.endsWith(".json")) return "application/json";
        String guess = URLConnection.guessContentTypeFromName(name);
        return guess == null ? "application/octet-stream" : guess;
    }

    private String detectFileType(String filename, String mime) {
        String lower = filename.toLowerCase();
        if (lower.endsWith(".csv") || lower.endsWith(".tsv")) return "CSV";
        if (lower.endsWith(".pbf") || lower.endsWith(".geojson") || lower.endsWith(".gpkg") || lower.endsWith(".shp") || lower.endsWith(".kml")) return "GIS";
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
