package com.datacollect.governance.mcp.tools;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FilePreviewHelperTest {

    @Test
    void binaryExtensionSkipsStreamAndReturnsMetadataOnly() throws Exception {
        AtomicInteger opens = new AtomicInteger(0);
        Map<String, Object> rec = Map.of(
                "name", "district-of-columbia-261222.osm.pbf",
                "folder_path", "/osm",
                "file_type", "GIS",
                "mime_type", "application/octet-stream",
                "size_bytes", 1234567L
        );

        Map<String, Object> res = FilePreviewHelper.buildPreview(77L, rec, Map.of("mode", "head"), () -> {
            opens.incrementAndGet();
            return new ByteArrayInputStream(new byte[]{0, 0, 0, 14});
        });

        assertEquals(0, opens.get(), "Known binary extension must not even open MinIO stream");
        assertEquals(Boolean.TRUE, res.get("isBinary"));
        assertEquals("meta", res.get("mode"));
        assertEquals(List.of("meta"), res.get("supportedModes"));
        assertEquals("district-of-columbia-261222.osm.pbf", res.get("fileName"));
        assertFalse(res.containsKey("previewText"), "Binary file must never emit garbled previewText");
        assertTrue(String.valueOf(res.get("note")).contains("二进制"));
    }

    @Test
    void unknownExtensionWithBinaryBytesIsDetectedBySniffing() throws Exception {
        Map<String, Object> rec = Map.of(
                "name", "raw-payload",
                "file_type", "OTHER",
                "mime_type", "application/octet-stream",
                "size_bytes", 16L
        );
        byte[] binary = new byte[]{0x00, 0x01, 0x02, (byte) 0xFF, (byte) 0xFE, 0x10};

        Map<String, Object> res = FilePreviewHelper.buildPreview(12L, rec, Map.of("mode", "head"),
                () -> new ByteArrayInputStream(binary));

        assertEquals(Boolean.TRUE, res.get("isBinary"));
        assertEquals("meta", res.get("mode"));
        assertFalse(res.containsKey("previewText"));
    }

    @Test
    void textFileDefaultsToMetaWithoutReadingContent() throws Exception {
        AtomicInteger opens = new AtomicInteger(0);
        Map<String, Object> rec = Map.of(
                "name", "roads.csv",
                "folder_path", "/osm",
                "file_type", "CSV",
                "mime_type", "text/csv",
                "size_bytes", 50000L
        );

        Map<String, Object> res = FilePreviewHelper.buildPreview(88L, rec, Map.of(), () -> {
            opens.incrementAndGet();
            return new ByteArrayInputStream("id,name\n1,test\n".getBytes(StandardCharsets.UTF_8));
        });

        assertEquals(0, opens.get(), "Default mode='meta' for known text file should not read stream");
        assertEquals(Boolean.FALSE, res.get("isBinary"));
        assertEquals("meta", res.get("mode"));
        assertEquals(List.of("meta", "head", "range"), res.get("supportedModes"));
        assertFalse(res.containsKey("previewText"));
    }

    @Test
    void textFileSupportsHeadAndPaginatedRange() throws Exception {
        String content = "line1,alpha\n".repeat(30);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> rec = Map.of(
                "name", "sample.csv",
                "file_type", "CSV",
                "mime_type", "text/csv",
                "size_bytes", (long) bytes.length
        );

        Map<String, Object> head = FilePreviewHelper.buildPreview(89L, rec,
                Map.of("mode", "head", "maxChars", 200),
                () -> new ByteArrayInputStream(bytes));

        assertEquals("head", head.get("mode"));
        assertEquals(200, ((String) head.get("previewText")).length());
        assertEquals(Boolean.TRUE, head.get("hasMore"));
        long nextOffset = ((Number) head.get("nextOffset")).longValue();
        assertEquals(200L, nextOffset);

        Map<String, Object> page2 = FilePreviewHelper.buildPreview(89L, rec,
                Map.of("mode", "range", "offset", nextOffset, "maxChars", 200),
                () -> new ByteArrayInputStream(bytes));

        assertEquals("range", page2.get("mode"));
        assertEquals(nextOffset, ((Number) page2.get("offset")).longValue());
        assertEquals(Boolean.FALSE, page2.get("hasMore"));
        assertEquals(content, String.valueOf(head.get("previewText")) + page2.get("previewText"));
    }
}
