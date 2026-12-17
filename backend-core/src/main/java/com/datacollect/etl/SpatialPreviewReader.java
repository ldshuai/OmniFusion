package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.function.Consumer;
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

/** 正式读取逐行交付，只有预览传入正数上限。 */
public final class SpatialPreviewReader {
    private static final GeometryFactory GEOM_FACTORY = new GeometryFactory(new PrecisionModel(), 4326);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SpatialPreviewReader() {}

    private static final class LimitReachedException extends RuntimeException {
        LimitReachedException() {
            super(null, null, false, false);
        }
    }

    public static void readCsvStream(
            InputStream rawStream,
            String fileName,
            String delimiterParam,
            boolean hasHeader,
            String columnNamesParam,
            String zipEntryName,
            String quoteChar, boolean includeRecordLocator,
            int maxRows, Consumer<Map<String, Object>> emit) throws IOException {
        String delim = unescapeDelimiter(delimiterParam);
        boolean noQuote = "NONE".equalsIgnoreCase(quoteChar);
        InputStream targetStream = unwrapArchiveStream(rawStream, fileName, zipEntryName);

        int count = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(targetStream, StandardCharsets.UTF_8), 65536)) {
            String[] headers = null;
            if (hasHeader) {
                String headerLine = br.readLine();
                if (headerLine == null) {
                    return;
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
            long lineNumber = 0;
            while ((line = br.readLine()) != null) {
                lineNumber++;
                if (lineNumber == 1 && !hasHeader) line = stripBom(line);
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
                // 与 Flink GenericCsvArchiveSource 一致，空行计入行号，表头不计。
                if (includeRecordLocator) row.put("_record_locator", fileName + ":" + lineNumber);
                emit.accept(row);
                if (maxRows > 0 && ++count >= maxRows) {
                    break;
                }
            }
        }
    }

    public static void readSpatialStream(
            InputStream rawStream,
            String fileName,
            String formatParam,
            String layerParam,
            String requiredTagKeysParam,
            int maxRows, Consumer<Map<String, Object>> emit) throws Exception {
        String fmt = detectFormat(formatParam, fileName);
        Set<String> requiredKeys = parseCsvSet(requiredTagKeysParam);
        switch (fmt) {
            case "OSM_PBF" -> readOsmPbf(rawStream, layerParam, requiredKeys, maxRows, emit);
            case "GEOJSON" -> readGeoJson(rawStream, requiredKeys, maxRows, emit);
            default -> throw new BusinessException("本地预览暂不支持该空间格式: " + fmt + "（正式运行请使用 Flink 引擎）");
        };
    }

    private static void readOsmPbf(
            InputStream rawStream, String layerParam, Set<String> requiredKeys, int limit, Consumer<Map<String, Object>> emit) throws IOException {
        WKBWriter wkbWriter = new WKBWriter(2, false);
        boolean acceptPoints = layerParam == null || layerParam.isBlank()
                || "ALL".equalsIgnoreCase(layerParam) || "points".equalsIgnoreCase(layerParam);

        OsmosisBinaryParser parser = new OsmosisBinaryParser();
        parser.setSink(new Sink() {
            private int count;
            @Override
            public void process(EntityContainer entityContainer) {
                Entity entity = entityContainer.getEntity();
                if (!(entity instanceof Node node)) return;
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
                emit.accept(row);
                if (limit > 0 && ++count >= limit) {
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
    }

    private static void readGeoJson(
            InputStream rawStream, Set<String> requiredKeys, int limit, Consumer<Map<String, Object>> emit) throws Exception {
        int count = 0;
        GeoJsonReader gjReader = new GeoJsonReader(GEOM_FACTORY);
        WKBWriter wkbWriter = new WKBWriter(2, false);
        int idx = 0;
        try (var parser = MAPPER.createParser(rawStream)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new BusinessException("GeoJSON 根节点应为对象");
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                parser.nextToken();
                if (!"features".equals(name)) {
                    parser.skipChildren();
                    continue;
                }
                if (!parser.isExpectedStartArrayToken()) throw new BusinessException("GeoJSON features 应为数组");
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    JsonNode feat = MAPPER.readTree(parser);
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
                    emit.accept(row);
                    if (limit > 0 && ++count >= limit) break;
                }
                return;
            }
            throw new BusinessException("GeoJSON 缺少 features 数组");
        }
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

    static String detectFormat(String formatParam, String fileName) {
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
