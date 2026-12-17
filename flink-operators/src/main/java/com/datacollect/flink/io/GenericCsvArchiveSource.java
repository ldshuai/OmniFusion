package com.datacollect.flink.io;

import com.datacollect.flink.GenericRow;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.fs.FileSystem;
import org.apache.flink.core.fs.Path;
import org.apache.flink.util.Collector;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 通用流式文本/TSV/CSV 与 ZIP/GZ 压缩归档输入源（直连 MinIO s3a:// 或本地文件系统）。
 */
public class GenericCsvArchiveSource extends RichFlatMapFunction<Integer, GenericRow> {
    private static final long serialVersionUID = 1L;

    private final String nodeId;
    private final String uri;
    private final String fileName;
    private final String delimiter;
    private final boolean hasHeader;
    private final String columnNames;
    private final String zipEntry;
    private final String quoteChar;
    private final long maxRows;

    private volatile boolean running = true;
    private transient LongCounter readCounter;

    public GenericCsvArchiveSource(
            String nodeId,
            String uri,
            String fileName,
            String delimiter,
            boolean hasHeader,
            String columnNames,
            String zipEntry,
            String quoteChar,
            long maxRows) {
        this.nodeId = nodeId;
        this.uri = uri;
        this.fileName = fileName;
        this.delimiter = delimiter;
        this.hasHeader = hasHeader;
        this.columnNames = columnNames;
        this.zipEntry = zipEntry;
        this.quoteChar = quoteChar;
        this.maxRows = maxRows;
    }

    @Override
    public void open(Configuration parameters) {
        this.readCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
    }

    private String[] headers(BufferedReader br, String delim, boolean noQuote) throws IOException {
        String[] names;
        if (hasHeader) {
            String line = br.readLine();
            if (line == null) return null;
            names = splitLine(stripBom(line), delim, noQuote);
        } else if (columnNames != null && !columnNames.isBlank()) {
            names = columnNames.split(",");
        } else return null;
        for (int i = 0; i < names.length; i++) {
            names[i] = names[i].trim().isEmpty() ? "c" + i : names[i].trim();
        }
        return names;
    }

    public List<String> columns() throws IOException {
        Path path = new Path(uri);
        String delim = unescapeDelimiter(delimiter);
        boolean noQuote = "NONE".equalsIgnoreCase(quoteChar);
        try (InputStream raw = path.getFileSystem().open(path);
             InputStream target = unwrapArchive(raw, fileName, zipEntry);
             BufferedReader br = new BufferedReader(new InputStreamReader(target, StandardCharsets.UTF_8))) {
            String[] names = headers(br, delim, noQuote);
            if (names != null) return List.of(names);
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                int width = splitLine(stripBom(line), delim, noQuote).length;
                return java.util.stream.IntStream.range(0, width).mapToObj(i -> "c" + i).toList();
            }
            throw new IOException("空 CSV 缺少列名，请指定自定义列名");
        }
    }

    @Override
    public void flatMap(Integer trigger, Collector<GenericRow> ctx) throws Exception {
        String delim = unescapeDelimiter(delimiter);
        boolean noQuote = "NONE".equalsIgnoreCase(quoteChar);
        Path fsPath = new Path(uri);
        FileSystem fs = fsPath.getFileSystem();

        try (InputStream raw = fs.open(fsPath);
             InputStream target = unwrapArchive(raw, fileName, zipEntry);
             BufferedReader br = new BufferedReader(new InputStreamReader(target, StandardCharsets.UTF_8), 131072)) {
            String[] headers = headers(br, delim, noQuote);
            if (hasHeader && headers == null) return;

            long lineNo = 0;
            long emitted = 0;
            String line;
            while (running && (line = br.readLine()) != null) {
                lineNo++;
                if (lineNo == 1 && !hasHeader) {
                    line = stripBom(line);
                }
                if (line.isEmpty()) continue;
                String[] vals = splitLine(line, delim, noQuote);
                if (headers == null) {
                    headers = new String[vals.length];
                    for (int i = 0; i < vals.length; i++) headers[i] = "c" + i;
                }
                GenericRow row = new GenericRow();
                int cols = Math.max(headers.length, vals.length);
                for (int i = 0; i < cols; i++) {
                    String colName = i < headers.length ? headers[i] : ("c" + i);
                    row.put(colName, i < vals.length ? vals[i] : null);
                }
                row.put("_record_locator", (fileName != null ? fileName : uri) + ":" + lineNo);
                ctx.collect(row);
                emitted++;
                readCounter.add(1L);
                if (maxRows > 0 && emitted >= maxRows) {
                    break;
                }
            }
        }
    }

    @Override
    public void close() {
        this.running = false;
    }

    private static InputStream unwrapArchive(InputStream raw, String fileName, String zipEntryName) throws IOException {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".zip")) {
            ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw, 131072), StandardCharsets.UTF_8);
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
            throw new IOException("ZIP archive does not contain matching text entry: " + zipEntryName);
        }
        if (lower.endsWith(".gz")) {
            return new GZIPInputStream(new BufferedInputStream(raw, 131072), 131072);
        }
        return new BufferedInputStream(raw, 131072);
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
}
