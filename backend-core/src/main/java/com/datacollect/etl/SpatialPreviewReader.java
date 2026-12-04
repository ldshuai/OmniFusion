package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import crosby.binary.file.BlockInputStream;
import crosby.binary.osmosis.OsmosisBinaryParser;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.geojson.GeoJsonReader;
import org.openstreetmap.osmosis.core.container.v0_6.EntityContainer;
import org.openstreetmap.osmosis.core.domain.v0_6.Entity;
import org.openstreetmap.osmosis.core.domain.v0_6.Node;
import org.openstreetmap.osmosis.core.domain.v0_6.Tag;
import org.openstreetmap.osmosis.core.task.v0_6.Sink;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 通用流式文本/ZIP 与空间矢量文件（OSM PBF / GeoJSON）本地试跑预览读取器。
 * 严格按 maxRows 截断流，避免在预运行阶段将 GB 级文件加载进 JVM 堆内存。
 */
public final class SpatialPreviewReader {
    private static final GeometryFactory GEOM_FACTORY = new GeometryFactory(new PrecisionModel(), 4326);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SpatialPreviewReader() {}

    private static final class LimitReachedException extends RuntimeException {
        LimitReachedException() {
            super(null, null, false, false);
        }
    }

    public static List<Map<String, Object>> readCsvStream(
            InputStream rawStream,
            String fileName,
            String delimiterParam,
            boolean hasHeader,
            String columnNamesParam,
            String zipEntryName,
            String quoteChar,
            int maxRows) throws IOException {
        String delim = unescapeDelimiter(delimiterParam);
        boolean noQuote = "NONE".equalsIgnoreCase(quoteChar);
        InputStream targetStream = unwrapArchiveStream(rawStream, fileName, zipEntryName);

        List<Map<String, Object>> rows = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(targetStream, StandardCharsets.UTF_8), 65536)) {
            String[] headers = null;
            if (hasHeader) {
                String headerLine = br.readLine();
                if (headerLine == null) {
                    return rows;
                }
                headerLine = stripBom(headerLine);
                headers = splitLine(headerLine, delim, noQuote);
                for (int i = 0; i < headers.length; i++) {
                    headers[i] = headers[i].trim().isEmpty() ? ("c" + i) : headers[i].trim();
                }
            } else if (columnNamesParam != null && !columnNamesParam.isBlank()) {
                String[] custom = columnNamesParam.split(",");
                headers = new String[custom.length];
                for (int i = 0; i < custom.length; i++) {
                    headers[i] = custom[i].trim().isEmpty() ? ("c" + i) : custom[i].trim();
                }
            }

            String line;
            boolean firstLine = !hasHeader;
            while ((line = br.readLine()) != null) {
                if (firstLine) {
                    line = stripBom(line);
                    firstLine = false;
                }
                if (line.isEmpty()) continue;
                String[] vals = splitLine(line, delim, noQuote);
                if (headers == null) {
                    headers = new String[vals.length];
                    for (int i = 0; i < vals.length; i++) {
                        headers[i] = "c" + i;
                    }
                }
                Map<String, Object> row = new LinkedHashMap<>();
                int cols = Math.max(headers.length, vals.length);
                for (int i = 0; i < cols; i++) {
                    String colName = i < headers.length ? headers[i] : ("c" + i);
                    row.put(colName, i < vals.length ? vals[i] : null);
                }
                rows.add(row);
                if (maxRows > 0 && rows.size() >= maxRows) {
                    break;
                }
            }
        }
        return rows;
    }

    public static List<Map<String, Object>> readSpatialStream(
            InputStream rawStream,
            String fileName,
            String formatParam,
            String layerParam,
            String requiredTagKeysParam,
            int maxRows) throws Exception {
        String fmt = detectFormat(formatParam, fileName);
        Set<String> requiredKeys = parseCsvSet(requiredTagKeysParam);
        int limit = maxRows > 0 ? maxRows : 500;
        return switch (fmt) {
            case "OSM_PBF" -> readOsmPbfPreview(rawStream, layerParam, requiredKeys, limit);
            case "GEOJSON" -> readGeoJsonPreview(rawStream, requiredKeys, limit);
            default -> throw new BusinessException("本地预览暂不支持该空间格式: " + fmt + "（正式运行请使用 Flink 引擎）");
        };
    }

    private static List<Map<String, Object>> readOsmPbfPreview(
            InputStream rawStream, String layerParam, Set<String> requiredKeys, int limit) throws IOException {
        List<Map<String, Object>> rows = new ArrayList<>(Math.min(limit, 512));
        WKBWriter wkbWriter = new WKBWriter(2, false);
        boolean acceptPoints = layerParam == null || layerParam.isBlank()
                || "ALL".equalsIgnoreCase(layerParam) || "points".equalsIgnoreCase(layerParam);

        OsmosisBinaryParser parser = new OsmosisBinaryParser();
        parser.setSink(new Sink() {
            @Override
            public void process(EntityContainer entityContainer) {
                Entity entity = entityContainer.getEntity();
                if (!(entity instanceof Node node)) {
                    if (!rows.isEmpty()) {
                        throw new LimitReachedException();
                    }
                    return;
                }
                if (!acceptPoints) return;
                Collection<Tag> tags = node.getTags();
                if (tags == null || tags.isEmpty()) return;

                Map<String, String> tagMap = new LinkedHashMap<>();
                boolean matchedKey = requiredKeys.isEmpty();
                for (Tag t : tags) {
                    tagMap.put(t.getKey(), t.getValue());
                    if (!matchedKey && requiredKeys.contains(t.getKey())) {
                        matchedKey = true;
                    }
                }
                if (!matchedKey) return;

                Geometry pt = GEOM_FACTORY.createPoint(new Coordinate(node.getLongitude(), node.getLatitude()));
                byte[] wkb = wkbWriter.write(pt);

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("fid", "node:" + node.getId());
                row.put("layer", "point");
                row.put("geom_wkb", bytesToHex(wkb));
                row.put("geom_wkb_bytes", wkb.length);
                try {
                    row.put("properties_json", MAPPER.writeValueAsString(tagMap));
                } catch (Exception e) {
                    row.put("properties_json", "{}");
                }
                rows.add(row);
                if (rows.size() >= limit) {
                    throw new LimitReachedException();
                }
            }

            @Override public void initialize(Map<String, Object> metaData) {}
            @Override public void complete() {}
            @Override public void close() {}
        });

        try {
            new BlockInputStream(new BufferedInputStream(rawStream, 65536), parser).process();
        } catch (LimitReachedException ignored) {
            // 达到预览上限立即中断流式读取
        }
        return rows;
    }

    private static List<Map<String, Object>> readGeoJsonPreview(
            InputStream rawStream, Set<String> requiredKeys, int limit) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        JsonNode root = MAPPER.readTree(rawStream);
        JsonNode features = root.path("features");
        if (!features.isArray()) return rows;
        GeoJsonReader gjReader = new GeoJsonReader(GEOM_FACTORY);
        WKBWriter wkbWriter = new WKBWriter(2, false);
        int idx = 0;
        for (JsonNode feat : features) {
            idx++;
            JsonNode props = feat.path("properties");
            if (!requiredKeys.isEmpty()) {
                boolean ok = false;
                for (String k : requiredKeys) {
                    if (props.hasNonNull(k) && !props.get(k).asText().isBlank()) {
                        ok = true;
                        break;
                    }
                }
                if (!ok) continue;
            }
            JsonNode geomNode = feat.path("geometry");
            if (geomNode.isMissingNode() || geomNode.isNull()) continue;
            Geometry g = gjReader.read(MAPPER.writeValueAsString(geomNode));
            byte[] wkb = wkbWriter.write(g);
            String kind = geometryKind(g);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fid", feat.hasNonNull("id") ? feat.get("id").asText() : ("feat:" + idx));
            row.put("layer", kind);
            row.put("geom_wkb", bytesToHex(wkb));
            row.put("geom_wkb_bytes", wkb.length);
            row.put("properties_json", props.isObject() ? MAPPER.writeValueAsString(props) : "{}");
            rows.add(row);
            if (rows.size() >= limit) break;
        }
        return rows;
    }

    private static InputStream unwrapArchiveStream(InputStream rawStream, String fileName, String zipEntryName) throws IOException {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".zip")) {
            ZipInputStream zis = new ZipInputStream(new BufferedInputStream(rawStream, 65536), StandardCharsets.UTF_8);
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (zipEntryName != null && !zipEntryName.isBlank()) {
                    if (name.equals(zipEntryName) || name.endsWith("/" + zipEntryName)) {
                        return zis;
                    }
                } else {
                    String el = name.toLowerCase(Locale.ROOT);
                    if (el.endsWith(".txt") || el.endsWith(".csv") || el.endsWith(".tsv")) {
                        return zis;
                    }
                }
            }
            zis.close();
            throw new BusinessException("ZIP 压缩包中未找到目标文本条目: " + (zipEntryName == null || zipEntryName.isBlank() ? "(默认 .txt/.csv/.tsv)" : zipEntryName));
        }
        if (lower.endsWith(".gz")) {
            return new GZIPInputStream(new BufferedInputStream(rawStream, 65536), 65536);
        }
        return new BufferedInputStream(rawStream, 65536);
    }

    private static String detectFormat(String formatParam, String fileName) {
        if (formatParam != null && !formatParam.isBlank() && !"AUTO".equalsIgnoreCase(formatParam)) {
            return formatParam.toUpperCase(Locale.ROOT);
        }
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pbf")) return "OSM_PBF";
        if (lower.endsWith(".geojson") || lower.endsWith(".json")) return "GEOJSON";
        if (lower.endsWith(".gpkg")) return "GEOPACKAGE";
        throw new BusinessException("无法自动识别空间文件格式: " + fileName);
    }

    private static String unescapeDelimiter(String raw) {
        if (raw == null || raw.isEmpty()) return ",";
        if ("\\t".equals(raw) || "TAB".equalsIgnoreCase(raw)) return "\t";
        return raw;
    }

    private static String stripBom(String line) {
        return line != null && !line.isEmpty() && line.charAt(0) == '\uFEFF' ? line.substring(1) : line;
    }

    private static String[] splitLine(String line, String delim, boolean noQuote) {
        if (noQuote || delim.length() != 1) {
            return line.split(java.util.regex.Pattern.quote(delim), -1);
        }
        char sep = delim.charAt(0);
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (ch == sep && !inQuotes) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    private static Set<String> parseCsvSet(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return set;
        for (String s : raw.split(",")) {
            if (!s.isBlank()) set.add(s.trim());
        }
        return set;
    }

    private static String geometryKind(Geometry g) {
        String t = g.getGeometryType();
        if (t.contains("Polygon")) return "area";
        if (t.contains("Line")) return "line";
        return "point";
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
