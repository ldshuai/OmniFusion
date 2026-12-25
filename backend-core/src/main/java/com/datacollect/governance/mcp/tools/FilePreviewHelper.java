package com.datacollect.governance.mcp.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 渐进式披露的文件预览构建器（L0 元信息 → L1 轻量文本头 → L2 分页精读）。
 * 对二进制文件严格拒绝强解为 UTF-8 乱码，避免无意义消耗模型上下文 Token。
 */
public final class FilePreviewHelper {

    public static final int DEFAULT_MAX_CHARS = 2000;
    public static final int MIN_MAX_CHARS = 200;
    public static final int MAX_MAX_CHARS = 8000;
    private static final int SNIFF_BYTES = 4096;
    private static final int MAX_READ_BYTES = 32 * 1024;

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "pbf", "zip", "gz", "tgz", "tar", "7z", "rar", "bz2", "xz",
            "parquet", "orc", "avro", "shp", "shx", "dbf",
            "glb", "b3dm", "i3dm", "pnts", "cmpt", "tif", "tiff",
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "mp3", "mp4", "wav", "avi", "mov", "mkv",
            "bin", "exe", "dll", "so", "jar", "class", "pyc", "sqlite", "db"
    );

    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "csv", "tsv", "json", "geojson", "jsonl", "ndjson",
            "xml", "kml", "gml", "yaml", "yml", "sql", "log", "ini", "conf", "properties",
            "html", "htm", "css", "js", "ts", "py", "java", "sh", "prj", "wkt", "svg"
    );

    private FilePreviewHelper() {}

    @FunctionalInterface
    public interface StreamOpener {
        InputStream open() throws IOException;
    }

    public static Map<String, Object> buildPreview(
            long id,
            Map<String, Object> rec,
            Map<String, Object> args,
            StreamOpener streamOpener
    ) throws IOException {
        String fileName = resolveFileName(rec);
        String folderPath = String.valueOf(rec.getOrDefault("folder_path", "/"));
        String fileType = String.valueOf(rec.getOrDefault("file_type", ""));
        String mimeType = String.valueOf(rec.getOrDefault("mime_type", "application/octet-stream"));
        long sizeBytes = rec.get("size_bytes") instanceof Number n ? n.longValue() : -1L;

        String mode = normalizeMode(args == null ? null : args.get("mode"));
        long offset = parseOffset(args == null ? null : args.get("offset"));
        int maxChars = parseMaxChars(args == null ? null : args.get("maxChars"));

        Boolean binaryHint = classifyByMetadata(fileName, mimeType);
        byte[] sniffed = null;
        boolean isBinary;
        if (binaryHint != null) {
            isBinary = binaryHint;
        } else {
            try (InputStream in = streamOpener.open()) {
                sniffed = readAtMost(in, SNIFF_BYTES);
            }
            isBinary = looksBinary(sniffed);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("fileName", fileName);
        out.put("folderPath", folderPath);
        out.put("fileType", fileType);
        out.put("mimeType", mimeType);
        if (sizeBytes >= 0) {
            out.put("sizeBytes", sizeBytes);
        }
        out.put("isBinary", isBinary);
        out.put("mode", isBinary ? "meta" : mode);
        out.put("supportedModes", isBinary ? List.of("meta") : List.of("meta", "head", "range"));
        out.put("previewUrl", "/api/files/" + id + "/preview");

        if (isBinary) {
            out.put("note", "该文件为二进制格式，不支持文本预览；如需解析、解压或入库，请使用对应的 ETL 算子、解压工具或专项治理流程。");
            return out;
        }

        if ("meta".equals(mode)) {
            out.put("note", "当前为元信息视图（L0）。如需查看文本内容，请传入 mode='head' 或 mode='range'（配合 offset/maxChars）按需分页读取。");
            return out;
        }

        long effectiveOffset = "head".equals(mode) ? 0L : offset;
        int readBudget = Math.min(MAX_READ_BYTES, Math.max(SNIFF_BYTES, maxChars * 4));
        byte[] raw;
        boolean streamHasMore;
        if (effectiveOffset == 0L && sniffed != null && sniffed.length < SNIFF_BYTES) {
            raw = sniffed;
            streamHasMore = false;
        } else {
            try (InputStream in = streamOpener.open()) {
                skipFully(in, effectiveOffset);
                byte[] buf = readAtMost(in, readBudget + 1);
                streamHasMore = buf.length > readBudget;
                if (streamHasMore) {
                    raw = new byte[readBudget];
                    System.arraycopy(buf, 0, raw, 0, readBudget);
                } else {
                    raw = buf;
                }
            }
        }

        if (effectiveOffset == 0L && looksBinary(raw)) {
            out.put("isBinary", true);
            out.put("mode", "meta");
            out.put("supportedModes", List.of("meta"));
            out.put("note", "该文件实测包含二进制内容，不支持文本预览；如需解析、解压或入库，请使用对应的 ETL 算子、解压工具或专项治理流程。");
            return out;
        }

        String decoded = decodeUtf8TrimTail(raw, streamHasMore);
        boolean charClipped = decoded.length() > maxChars;
        String previewText = charClipped ? decoded.substring(0, maxChars) : decoded;
        int consumedBytes = previewText.getBytes(StandardCharsets.UTF_8).length;
        boolean hasMore = charClipped || streamHasMore;

        out.put("offset", effectiveOffset);
        out.put("returnedChars", previewText.length());
        out.put("hasMore", hasMore);
        if (hasMore) {
            out.put("nextOffset", effectiveOffset + consumedBytes);
        }
        out.put("previewText", previewText);
        return out;
    }

    static Boolean classifyByMetadata(String fileName, String mimeType) {
        String ext = extractExtension(fileName);
        if (!ext.isEmpty()) {
            if (BINARY_EXTENSIONS.contains(ext)) return Boolean.TRUE;
            if (TEXT_EXTENSIONS.contains(ext)) return Boolean.FALSE;
        }
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT).trim();
        int semi = mime.indexOf(';');
        if (semi >= 0) mime = mime.substring(0, semi).trim();
        if (mime.isEmpty() || "application/octet-stream".equals(mime)) {
            return null;
        }
        if ("image/svg+xml".equals(mime)) return Boolean.FALSE;
        if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml")
                || mime.contains("yaml") || mime.contains("csv") || mime.contains("javascript")) {
            return Boolean.FALSE;
        }
        if (mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/")
                || mime.contains("zip") || mime.contains("gzip") || mime.contains("pdf")
                || mime.contains("ms-excel") || mime.contains("openxmlformats") || mime.contains("protobuf")) {
            return Boolean.TRUE;
        }
        return null;
    }

    static boolean looksBinary(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        int controlCount = 0;
        for (byte b : bytes) {
            int u = b & 0xFF;
            if (u == 0) return true;
            if ((u < 0x20 && u != 0x09 && u != 0x0A && u != 0x0D) || u == 0x7F) {
                controlCount++;
            }
        }
        if (controlCount * 20 > bytes.length) {
            return true;
        }
        int validLen = trimTrailingIncompleteUtf8(bytes);
        if (validLen <= 0) return true;
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes, 0, validLen));
            return false;
        } catch (CharacterCodingException e) {
            return true;
        }
    }

    private static String decodeUtf8TrimTail(byte[] bytes, boolean mayBeTruncated) {
        int len = mayBeTruncated ? trimTrailingIncompleteUtf8(bytes) : bytes.length;
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }

    private static int trimTrailingIncompleteUtf8(byte[] bytes) {
        int len = bytes.length;
        int check = Math.min(3, len);
        for (int back = 1; back <= check; back++) {
            int b = bytes[len - back] & 0xFF;
            if ((b & 0x80) == 0) {
                return len;
            }
            if ((b & 0xC0) == 0xC0) {
                int expected = (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : (b & 0xF8) == 0xF0 ? 4 : 1;
                return back < expected ? len - back : len;
            }
        }
        return len;
    }

    private static String resolveFileName(Map<String, Object> rec) {
        for (String key : List.of("name", "file_name", "original_name")) {
            Object v = rec.get(key);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v).trim();
            }
        }
        return "";
    }

    private static String extractExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) return "";
        String clean = fileName.trim();
        int slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
        if (slash >= 0) clean = clean.substring(slash + 1);
        int dot = clean.lastIndexOf('.');
        if (dot <= 0 || dot == clean.length() - 1) return "";
        return clean.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String normalizeMode(Object raw) {
        if (raw == null) return "meta";
        String m = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if ("head".equals(m) || "range".equals(m) || "meta".equals(m)) return m;
        return "meta";
    }

    private static long parseOffset(Object raw) {
        if (raw instanceof Number n) return Math.max(0L, n.longValue());
        if (raw != null) {
            try {
                return Math.max(0L, Long.parseLong(String.valueOf(raw).trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0L;
    }

    private static int parseMaxChars(Object raw) {
        int val = DEFAULT_MAX_CHARS;
        if (raw instanceof Number n) {
            val = n.intValue();
        } else if (raw != null) {
            try {
                val = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, val));
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long remaining = n;
        byte[] discard = new byte[4096];
        while (remaining > 0) {
            int read = in.read(discard, 0, (int) Math.min(discard.length, remaining));
            if (read < 0) break;
            remaining -= read;
        }
    }

    private static byte[] readAtMost(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }
}
