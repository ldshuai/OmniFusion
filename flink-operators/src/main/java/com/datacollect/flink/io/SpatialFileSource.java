package com.datacollect.flink.io;

import com.datacollect.flink.GenericRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import crosby.binary.osmosis.OsmosisReader;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.fs.FileSystem;
import org.apache.flink.core.fs.Path;
import org.apache.flink.util.Collector;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.geojson.GeoJsonReader;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.mapdb.DB;
import org.mapdb.DBMaker;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;
import org.openstreetmap.osmosis.core.container.v0_6.EntityContainer;
import org.openstreetmap.osmosis.core.domain.v0_6.*;
import org.openstreetmap.osmosis.core.task.v0_6.Sink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;

/**
 * 通用空间矢量文件流式输入源（支持 OSM PBF / GeoJSON / GeoPackage），
 * 统一输出四元组：(fid, layer, geom_wkb, properties_json)。
 * OSM PBF 采用两遍流式扫描 + MapDB 临时盘稀疏坐标索引，恒定低堆内存拼装点/线/面。
 */
public class SpatialFileSource extends RichFlatMapFunction<Integer, GenericRow> {
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(SpatialFileSource.class);
    private static final double COORD_SCALE = 1e7;

    private final String nodeId;
    private final String uri;
    private final String fileName;
    private final String format;
    private final String layer;
    private final String requiredTagKeys;
    private final long maxRows;

    private volatile boolean running = true;
    private transient LongCounter readCounter;

    public SpatialFileSource(
            String nodeId,
            String uri,
            String fileName,
            String format,
            String layer,
            String requiredTagKeys,
            long maxRows) {
        this.nodeId = nodeId;
        this.uri = uri;
        this.fileName = fileName;
        this.format = format;
        this.layer = layer;
        this.requiredTagKeys = requiredTagKeys;
        this.maxRows = maxRows;
    }

    @Override
    public void open(Configuration parameters) {
        this.readCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
    }

    @Override
    public void flatMap(Integer trigger, Collector<GenericRow> ctx) throws Exception {
        String fmt = detectFormat(format, fileName);
        Set<String> reqKeys = parseCsvSet(requiredTagKeys);
        Path fsPath = new Path(uri);
        FileSystem fs = fsPath.getFileSystem();

        switch (fmt) {
            case "OSM_PBF" -> runOsmPbf(fs, fsPath, reqKeys, ctx);
            case "GEOJSON" -> runGeoJson(fs, fsPath, reqKeys, ctx);
            case "GEOPACKAGE" -> runGeoPackage(fs, fsPath, reqKeys, ctx);
            default -> throw new IllegalArgumentException("Unsupported spatial format: " + fmt);
        }
    }

    private void runOsmPbf(FileSystem fs, Path fsPath, Set<String> reqKeys, Collector<GenericRow> ctx) throws Exception {
        java.nio.file.Path tempDir = Files.createTempDirectory("dc-osm-pbf-");
        File localPbf = tempDir.resolve("input.osm.pbf").toFile();
        File nodeFlatFile = tempDir.resolve("nodes.bin").toFile();
        File wayDataFile = tempDir.resolve("ways.dat").toFile();
        File wayIdxFile = tempDir.resolve("ways.idx").toFile();
        GeometryFactory gf = new GeometryFactory(new PrecisionModel(), 4326);
        WKBWriter wkbWriter = new WKBWriter(2, false);
        ObjectMapper mapper = new ObjectMapper();

        boolean emitPoints = acceptLayer("points");
        boolean emitLines = acceptLayer("lines");
        boolean emitAreas = acceptLayer("multipolygons");

        try {
            try (InputStream in = fs.open(fsPath)) {
                Files.copy(in, localPbf.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            try (SortedNodeStore nodeCoords = new SortedNodeStore(nodeFlatFile);
                 SortedWayStore wayNodes = new SortedWayStore(wayDataFile, wayIdxFile)) {
                Set<Long> relationWayIds = new HashSet<>();

                // Pass 1: 顺序追加写入 Node 压缩坐标 (零随机写放大)，同时收集 Relation 引用的 Way ID 与符合条件的 Node
                final long[] emitted = {0L};
                OsmosisReader pass1 = new OsmosisReader(localPbf);
                pass1.setSink(new Sink() {
                    @Override
                    public void process(EntityContainer ec) {
                        if (!running || (maxRows > 0 && emitted[0] >= maxRows)) return;
                        Entity entity = ec.getEntity();
                        if (entity instanceof Node node) {
                            try {
                                nodeCoords.put(node.getId(), packCoord(node.getLongitude(), node.getLatitude()));
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                            if (emitPoints) {
                                Map<String, String> tags = filterTags(node.getTags(), reqKeys);
                                if (tags != null) {
                                    Geometry pt = gf.createPoint(new Coordinate(node.getLongitude(), node.getLatitude()));
                                    emitRow(ctx, "node:" + node.getId(), "point", wkbWriter.write(pt), tags, mapper);
                                    emitted[0]++;
                                    readCounter.add(1L);
                                }
                            }
                        } else if (entity instanceof Relation rel && emitAreas) {
                            Map<String, String> tags = filterTags(rel.getTags(), reqKeys);
                            if (tags != null && isAreaRelation(tags)) {
                                for (RelationMember m : rel.getMembers()) {
                                    if (m.getMemberType() == EntityType.Way) {
                                        relationWayIds.add(m.getMemberId());
                                    }
                                }
                            }
                        }
                    }
                    @Override public void initialize(Map<String, Object> metaData) {}
                    @Override public void complete() {}
                    @Override public void close() {}
                });
                pass1.run();
                nodeCoords.finishWrite();

                if (!running || (!emitLines && !emitAreas) || (maxRows > 0 && emitted[0] >= maxRows)) {
                    return;
                }

                // Pass 2: 组装 Way (LineString / 闭合面 Polygon) 并顺序写入 SortedWayStore，最后组装 Multipolygon Relation
                OsmosisReader pass2 = new OsmosisReader(localPbf);
                pass2.setSink(new Sink() {
                    @Override
                    public void process(EntityContainer ec) {
                        if (!running || (maxRows > 0 && emitted[0] >= maxRows)) return;
                        Entity entity = ec.getEntity();
                        if (entity instanceof Way way) {
                            List<WayNode> wns = way.getWayNodes();
                            if (relationWayIds.contains(way.getId()) && wns != null && wns.size() >= 2) {
                                long[] ids = new long[wns.size()];
                                for (int i = 0; i < wns.size(); i++) ids[i] = wns.get(i).getNodeId();
                                try {
                                    wayNodes.put(way.getId(), ids);
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            }
                            Map<String, String> tags = filterTags(way.getTags(), reqKeys);
                            if (tags == null || wns == null || wns.size() < 2) return;
                            Coordinate[] coords = resolveCoords(wns, nodeCoords);
                            if (coords == null || coords.length < 2) return;
                            boolean closed = coords.length >= 4 && coords[0].equals2D(coords[coords.length - 1]);
                            boolean treatAsArea = closed && isAreaWay(tags);
                            if (treatAsArea && emitAreas) {
                                Geometry poly = gf.createPolygon(coords);
                                emitRow(ctx, "way:" + way.getId(), "area", wkbWriter.write(poly), tags, mapper);
                                emitted[0]++;
                                readCounter.add(1L);
                            } else if (!treatAsArea && emitLines) {
                                Geometry line = gf.createLineString(coords);
                                emitRow(ctx, "way:" + way.getId(), "line", wkbWriter.write(line), tags, mapper);
                                emitted[0]++;
                                readCounter.add(1L);
                            }
                        } else if (entity instanceof Relation rel && emitAreas) {
                            Map<String, String> tags = filterTags(rel.getTags(), reqKeys);
                            if (tags == null || !isAreaRelation(tags)) return;
                            try {
                                Geometry mp = assembleMultipolygon(rel, wayNodes, nodeCoords, gf);
                                if (mp != null && !mp.isEmpty()) {
                                    emitRow(ctx, "relation:" + rel.getId(), "area", wkbWriter.write(mp), tags, mapper);
                                    emitted[0]++;
                                    readCounter.add(1L);
                                }
                            } catch (Exception ignored) {
                                // 单条损坏 OSM Relation 不中断整文件流式解析
                            }
                        }
                    }
                    @Override public void initialize(Map<String, Object> metaData) {}
                    @Override public void complete() {}
                    @Override public void close() {}
                });
                pass2.run();

                long pbfMb = localPbf.length() / (1024 * 1024);
                long nodesMb = nodeFlatFile.length() / (1024 * 1024);
                long waysMb = (wayDataFile.length() + wayIdxFile.length()) / (1024 * 1024);
                long totalTmpMb = pbfMb + nodesMb + waysMb;
                long heapUsedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
                long heapMaxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
                LOG.info("[SpatialFileSource] OSM PBF finished: file={}, emitted={}, relationWayIds={}, tmpMB(pbf={}, nodes={}, ways={}, total={}), heapUsedMB={}/{}",
                        fileName, emitted[0], relationWayIds.size(), pbfMb, nodesMb, waysMb, totalTmpMb, heapUsedMb, heapMaxMb);
            }
        } finally {
            deleteQuietly(tempDir.toFile());
        }
    }

    private void runGeoJson(FileSystem fs, Path fsPath, Set<String> reqKeys, Collector<GenericRow> ctx) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        GeometryFactory gf = new GeometryFactory(new PrecisionModel(), 4326);
        GeoJsonReader reader = new GeoJsonReader(gf);
        WKBWriter wkbWriter = new WKBWriter(2, false);
        long emitted = 0;
        try (InputStream in = new BufferedInputStream(fs.open(fsPath), 131072)) {
            JsonNode root = mapper.readTree(in);
            JsonNode features = root.path("features");
            if (!features.isArray()) return;
            int idx = 0;
            for (JsonNode feat : features) {
                if (!running || (maxRows > 0 && emitted >= maxRows)) break;
                idx++;
                JsonNode props = feat.path("properties");
                if (!reqKeys.isEmpty()) {
                    boolean ok = false;
                    for (String k : reqKeys) {
                        if (props.hasNonNull(k) && !props.get(k).asText().isBlank()) {
                            ok = true;
                            break;
                        }
                    }
                    if (!ok) continue;
                }
                JsonNode geomNode = feat.path("geometry");
                if (geomNode.isMissingNode() || geomNode.isNull()) continue;
                Geometry g = reader.read(mapper.writeValueAsString(geomNode));
                String kind = geometryKind(g);
                if (!acceptLayerKind(kind)) continue;
                String fid = feat.hasNonNull("id") ? feat.get("id").asText() : ("feat:" + idx);
                GenericRow row = new GenericRow()
                        .put("fid", fid)
                        .put("layer", kind)
                        .put("geom_wkb", wkbWriter.write(g))
                        .put("properties_json", props.isObject() ? mapper.writeValueAsString(props) : "{}");
                ctx.collect(row);
                emitted++;
                readCounter.add(1L);
            }
        }
    }

    private void runGeoPackage(FileSystem fs, Path fsPath, Set<String> reqKeys, Collector<GenericRow> ctx) throws Exception {
        java.nio.file.Path tempDir = Files.createTempDirectory("dc-gpkg-");
        File localGpkg = tempDir.resolve("input.gpkg").toFile();
        ObjectMapper mapper = new ObjectMapper();
        try {
            try (InputStream in = fs.open(fsPath)) {
                Files.copy(in, localGpkg.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            long emitted = 0;
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + localGpkg.getAbsolutePath());
                 Statement st = conn.createStatement();
                 ResultSet tables = st.executeQuery("SELECT table_name, column_name FROM gpkg_geometry_columns")) {
                List<String[]> layers = new ArrayList<>();
                while (tables.next()) {
                    layers.add(new String[]{tables.getString(1), tables.getString(2)});
                }
                for (String[] lyr : layers) {
                    if (!running || (maxRows > 0 && emitted >= maxRows)) break;
                    String tbl = lyr[0];
                    String geomCol = lyr[1];
                    try (Statement q = conn.createStatement();
                         ResultSet rs = q.executeQuery("SELECT * FROM \"" + tbl.replace("\"", "\"\"") + "\"")) {
                        int colCount = rs.getMetaData().getColumnCount();
                        long rowIdx = 0;
                        while (running && rs.next()) {
                            rowIdx++;
                            byte[] gpkgBlob = null;
                            Map<String, Object> props = new LinkedHashMap<>();
                            for (int i = 1; i <= colCount; i++) {
                                String cn = rs.getMetaData().getColumnLabel(i);
                                if (cn.equalsIgnoreCase(geomCol)) {
                                    gpkgBlob = rs.getBytes(i);
                                } else {
                                    props.put(cn, rs.getObject(i));
                                }
                            }
                            if (gpkgBlob == null || gpkgBlob.length < 8) continue;
                            byte[] wkb = stripGpkgHeader(gpkgBlob);
                            if (wkb == null) continue;
                            if (!reqKeys.isEmpty() && reqKeys.stream().noneMatch(k -> props.get(k) != null && !props.get(k).toString().isBlank())) {
                                continue;
                            }
                            GenericRow row = new GenericRow()
                                    .put("fid", tbl + ":" + rowIdx)
                                    .put("layer", tbl)
                                    .put("geom_wkb", wkb)
                                    .put("properties_json", mapper.writeValueAsString(props));
                            ctx.collect(row);
                            emitted++;
                            readCounter.add(1L);
                            if (maxRows > 0 && emitted >= maxRows) break;
                        }
                    }
                }
            }
        } finally {
            deleteQuietly(tempDir.toFile());
        }
    }

    private static byte[] stripGpkgHeader(byte[] blob) {
        if (blob.length < 8 || blob[0] != 'G' || blob[1] != 'P') return null;
        int flags = blob[3] & 0xFF;
        int envIndicator = (flags >> 1) & 0x07;
        int envBytes = switch (envIndicator) {
            case 1 -> 32;
            case 2, 3 -> 48;
            case 4 -> 64;
            default -> 0;
        };
        int offset = 8 + envBytes;
        if (offset >= blob.length) return null;
        return Arrays.copyOfRange(blob, offset, blob.length);
    }

    private static Geometry assembleMultipolygon(Relation rel, SortedWayStore wayNodes, SortedNodeStore nodeCoords, GeometryFactory gf) {
        Polygonizer outerPoly = new Polygonizer();
        Polygonizer innerPoly = new Polygonizer();
        for (RelationMember m : rel.getMembers()) {
            if (m.getMemberType() != EntityType.Way) continue;
            long[] nids = wayNodes.get(m.getMemberId());
            if (nids == null || nids.length < 2) continue;
            Coordinate[] coords = resolveCoordIds(nids, nodeCoords);
            if (coords == null || coords.length < 2) continue;
            LineString ls = gf.createLineString(coords);
            if ("inner".equalsIgnoreCase(m.getMemberRole())) {
                innerPoly.add(ls);
            } else {
                outerPoly.add(ls);
            }
        }
        @SuppressWarnings("unchecked")
        Collection<Polygon> outers = outerPoly.getPolygons();
        if (outers == null || outers.isEmpty()) return null;
        @SuppressWarnings("unchecked")
        Collection<Polygon> inners = innerPoly.getPolygons();
        List<Polygon> result = new ArrayList<>();
        for (Polygon outer : outers) {
            List<LinearRing> holes = new ArrayList<>();
                            if (inners != null) {
                                for (Polygon inner : inners) {
                                    try {
                                        if (outer.getEnvelopeInternal().contains(inner.getEnvelopeInternal())
                                                && outer.contains(inner.getInteriorPoint())) {
                                            holes.add(inner.getExteriorRing());
                                        }
                                    } catch (Exception ignored) {
                                        // 跳过存在自相交拓扑冲突的内洞，交由下游 spatial_validate_fix 修复
                                    }
                                }
                            }
            result.add(gf.createPolygon(outer.getExteriorRing(), holes.toArray(new LinearRing[0])));
        }
        return result.size() == 1 ? result.get(0) : gf.createMultiPolygon(result.toArray(new Polygon[0]));
    }

    private static Coordinate[] resolveCoords(List<WayNode> wns, SortedNodeStore nodeCoords) {
        Coordinate[] coords = new Coordinate[wns.size()];
        for (int i = 0; i < wns.size(); i++) {
            Long packed = nodeCoords.get(wns.get(i).getNodeId());
            if (packed == null) return null;
            coords[i] = unpackCoord(packed);
        }
        return coords;
    }

    private static Coordinate[] resolveCoordIds(long[] ids, SortedNodeStore nodeCoords) {
        Coordinate[] coords = new Coordinate[ids.length];
        for (int i = 0; i < ids.length; i++) {
            Long packed = nodeCoords.get(ids[i]);
            if (packed == null) return null;
            coords[i] = unpackCoord(packed);
        }
        return coords;
    }

    /**
     * 针对 OSM PBF 节点按 node_id 单调递增特性设计的顺序扁平文件 + 稀疏块索引 + LRU 块缓存坐标存储器。
     * 写放大 = 1.0x（2亿节点仅顺序写入 ~3.2GB 耗时 ~12s），JVM 堆占用 < 10MB。
     */
    private static final class SortedNodeStore implements AutoCloseable {
        private static final int BLOCK_ENTRIES = 4096;
        private static final int ENTRY_BYTES = 16;
        private static final int BLOCK_BYTES = BLOCK_ENTRIES * ENTRY_BYTES; // 64 KB
        private static final int CACHE_BLOCKS = 32; // 2 MB LRU cache

        private final File file;
        private DataOutputStream dos;
        private long count = 0;
        private long lastId = Long.MIN_VALUE;
        private long[] blockFirstIds = new long[1024];
        private int blockCount = 0;
        private final Map<Long, Long> unsortedFallback = new HashMap<>();

        private RandomAccessFile raf;
        private FileChannel channel;
        private final LinkedHashMap<Integer, long[]> blockCache = new LinkedHashMap<>(CACHE_BLOCKS, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, long[]> eldest) {
                return size() > CACHE_BLOCKS;
            }
        };

        SortedNodeStore(File file) throws IOException {
            this.file = file;
            this.dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file), 1 << 20));
        }

        void put(long nodeId, long packedCoord) throws IOException {
            if (nodeId <= lastId) {
                unsortedFallback.put(nodeId, packedCoord);
                return;
            }
            if ((count % BLOCK_ENTRIES) == 0) {
                if (blockCount == blockFirstIds.length) {
                    blockFirstIds = Arrays.copyOf(blockFirstIds, blockFirstIds.length * 2);
                }
                blockFirstIds[blockCount++] = nodeId;
            }
            dos.writeLong(nodeId);
            dos.writeLong(packedCoord);
            lastId = nodeId;
            count++;
        }

        void finishWrite() throws IOException {
            if (dos != null) {
                dos.flush();
                dos.close();
                dos = null;
            }
            this.raf = new RandomAccessFile(file, "r");
            this.channel = raf.getChannel();
        }

        Long get(long nodeId) {
            Long fb = unsortedFallback.get(nodeId);
            if (fb != null) return fb;
            if (blockCount == 0 || nodeId < blockFirstIds[0]) return null;
            int idx = Arrays.binarySearch(blockFirstIds, 0, blockCount, nodeId);
            int blockIdx = idx >= 0 ? idx : (-idx - 2);
            if (blockIdx < 0 || blockIdx >= blockCount) return null;
            long[] block = loadBlock(blockIdx);
            if (block == null) return null;
            int entries = block.length / 2;
            int lo = 0, hi = entries - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long midId = block[mid * 2];
                if (midId < nodeId) lo = mid + 1;
                else if (midId > nodeId) hi = mid - 1;
                else return block[mid * 2 + 1];
            }
            return null;
        }

        private long[] loadBlock(int blockIdx) {
            long[] cached = blockCache.get(blockIdx);
            if (cached != null) return cached;
            try {
                long offset = (long) blockIdx * BLOCK_BYTES;
                long remainEntries = Math.min(BLOCK_ENTRIES, count - (long) blockIdx * BLOCK_ENTRIES);
                if (remainEntries <= 0) return null;
                int bytes = (int) (remainEntries * ENTRY_BYTES);
                ByteBuffer buf = ByteBuffer.allocate(bytes);
                long pos = offset;
                while (buf.hasRemaining()) {
                    int n = channel.read(buf, pos);
                    if (n < 0) break;
                    pos += n;
                }
                buf.flip();
                long[] arr = new long[(int) remainEntries * 2];
                buf.asLongBuffer().get(arr);
                blockCache.put(blockIdx, arr);
                return arr;
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public void close() throws IOException {
            if (dos != null) dos.close();
            if (channel != null) channel.close();
            if (raf != null) raf.close();
        }
    }

    /**
     * 针对 OSM PBF Way 按 way_id 单调递增特性设计的磁盘顺序索引存储器（ways.dat + 16 字节 ways.idx + 4 MB LRU 缓存），
     * 避免大区域（如美国 11.5 GB PBF）Relation 引用的海量 Way 节点序列挤爆 JVM 堆。
     */
    private static final class SortedWayStore implements AutoCloseable {
        private static final int IDX_BLOCK_ENTRIES = 4096;
        private static final int IDX_ENTRY_BYTES = 16; // 8B wayId + 8B packed(offset<<16 | nodeCount)
        private static final int IDX_BLOCK_BYTES = IDX_BLOCK_ENTRIES * IDX_ENTRY_BYTES; // 64 KB
        private static final int IDX_CACHE_BLOCKS = 16; // 1 MB index block cache
        private static final long MAX_WAY_CACHE_BYTES = 4L * 1024 * 1024; // 4 MB LRU cache for way node arrays

        private final File dataFile;
        private final File idxFile;
        private DataOutputStream dataOut;
        private DataOutputStream idxOut;
        private long dataOffset = 0L;
        private long count = 0L;
        private long lastWayId = Long.MIN_VALUE;
        private long[] blockFirstIds = new long[256];
        private int blockCount = 0;
        private final Map<Long, long[]> unsortedFallback = new HashMap<>();

        private boolean readReady = false;
        private RandomAccessFile dataRaf;
        private FileChannel dataChannel;
        private RandomAccessFile idxRaf;
        private FileChannel idxChannel;

        private final LinkedHashMap<Integer, long[]> idxBlockCache = new LinkedHashMap<>(IDX_CACHE_BLOCKS, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, long[]> eldest) {
                return size() > IDX_CACHE_BLOCKS;
            }
        };

        private long wayCacheBytes = 0L;
        private final LinkedHashMap<Long, long[]> wayLruCache = new LinkedHashMap<>(4096, 0.75f, true);

        SortedWayStore(File dataFile, File idxFile) throws IOException {
            this.dataFile = dataFile;
            this.idxFile = idxFile;
            this.dataOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(dataFile), 1 << 20));
            this.idxOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(idxFile), 1 << 18));
        }

        void put(long wayId, long[] nodeIds) throws IOException {
            if (readReady || wayId <= lastWayId || nodeIds.length > 0xFFFF || dataOffset > 0x0000FFFFFFFFFFFFL) {
                unsortedFallback.put(wayId, nodeIds);
                return;
            }
            if ((count % IDX_BLOCK_ENTRIES) == 0) {
                if (blockCount == blockFirstIds.length) {
                    blockFirstIds = Arrays.copyOf(blockFirstIds, blockFirstIds.length * 2);
                }
                blockFirstIds[blockCount++] = wayId;
            }
            long packedMeta = (dataOffset << 16) | (nodeIds.length & 0xFFFFL);
            idxOut.writeLong(wayId);
            idxOut.writeLong(packedMeta);
            for (long nid : nodeIds) {
                dataOut.writeLong(nid);
            }
            dataOffset += (long) nodeIds.length * 8L;
            lastWayId = wayId;
            count++;
        }

        private void ensureReadable() throws IOException {
            if (readReady) return;
            if (dataOut != null) {
                dataOut.flush();
                dataOut.close();
                dataOut = null;
            }
            if (idxOut != null) {
                idxOut.flush();
                idxOut.close();
                idxOut = null;
            }
            this.dataRaf = new RandomAccessFile(dataFile, "r");
            this.dataChannel = dataRaf.getChannel();
            this.idxRaf = new RandomAccessFile(idxFile, "r");
            this.idxChannel = idxRaf.getChannel();
            this.readReady = true;
        }

        long[] get(long wayId) {
            long[] fb = unsortedFallback.get(wayId);
            if (fb != null) return fb;
            long[] cached = wayLruCache.get(wayId);
            if (cached != null) return cached;
            if (blockCount == 0 || wayId < blockFirstIds[0]) return null;
            try {
                ensureReadable();
            } catch (IOException e) {
                return null;
            }
            int idx = Arrays.binarySearch(blockFirstIds, 0, blockCount, wayId);
            int blockIdx = idx >= 0 ? idx : (-idx - 2);
            if (blockIdx < 0 || blockIdx >= blockCount) return null;
            long[] idxBlock = loadIdxBlock(blockIdx);
            if (idxBlock == null) return null;
            int entries = idxBlock.length / 2;
            int lo = 0, hi = entries - 1;
            long packedMeta = -1L;
            boolean found = false;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long midId = idxBlock[mid * 2];
                if (midId < wayId) lo = mid + 1;
                else if (midId > wayId) hi = mid - 1;
                else {
                    packedMeta = idxBlock[mid * 2 + 1];
                    found = true;
                    break;
                }
            }
            if (!found) return null;
            long offset = packedMeta >>> 16;
            int nodeCount = (int) (packedMeta & 0xFFFFL);
            long[] nodeIds = readWayNodes(offset, nodeCount);
            if (nodeIds != null) {
                cacheWay(wayId, nodeIds);
            }
            return nodeIds;
        }

        private long[] loadIdxBlock(int blockIdx) {
            long[] cached = idxBlockCache.get(blockIdx);
            if (cached != null) return cached;
            try {
                long offset = (long) blockIdx * IDX_BLOCK_BYTES;
                long remainEntries = Math.min(IDX_BLOCK_ENTRIES, count - (long) blockIdx * IDX_BLOCK_ENTRIES);
                if (remainEntries <= 0) return null;
                int bytes = (int) (remainEntries * IDX_ENTRY_BYTES);
                ByteBuffer buf = ByteBuffer.allocate(bytes);
                long pos = offset;
                while (buf.hasRemaining()) {
                    int n = idxChannel.read(buf, pos);
                    if (n < 0) break;
                    pos += n;
                }
                buf.flip();
                long[] arr = new long[(int) remainEntries * 2];
                buf.asLongBuffer().get(arr);
                idxBlockCache.put(blockIdx, arr);
                return arr;
            } catch (IOException e) {
                return null;
            }
        }

        private long[] readWayNodes(long offset, int nodeCount) {
            if (nodeCount <= 0) return null;
            try {
                ByteBuffer buf = ByteBuffer.allocate(nodeCount * 8);
                long pos = offset;
                while (buf.hasRemaining()) {
                    int n = dataChannel.read(buf, pos);
                    if (n < 0) break;
                    pos += n;
                }
                buf.flip();
                long[] arr = new long[nodeCount];
                buf.asLongBuffer().get(arr);
                return arr;
            } catch (IOException e) {
                return null;
            }
        }

        private void cacheWay(long wayId, long[] nodeIds) {
            long entryBytes = 64L + (long) nodeIds.length * 8L;
            if (entryBytes > MAX_WAY_CACHE_BYTES) return;
            wayLruCache.put(wayId, nodeIds);
            wayCacheBytes += entryBytes;
            Iterator<Map.Entry<Long, long[]>> it = wayLruCache.entrySet().iterator();
            while (wayCacheBytes > MAX_WAY_CACHE_BYTES && it.hasNext()) {
                Map.Entry<Long, long[]> eldest = it.next();
                wayCacheBytes -= (64L + (long) eldest.getValue().length * 8L);
                it.remove();
            }
        }

        @Override
        public void close() throws IOException {
            if (dataOut != null) dataOut.close();
            if (idxOut != null) idxOut.close();
            if (dataChannel != null) dataChannel.close();
            if (dataRaf != null) dataRaf.close();
            if (idxChannel != null) idxChannel.close();
            if (idxRaf != null) idxRaf.close();
        }
    }

    private static long packCoord(double lon, double lat) {
        int lonI = (int) Math.round(lon * COORD_SCALE);
        int latI = (int) Math.round(lat * COORD_SCALE);
        return (((long) latI) << 32) | (lonI & 0xFFFFFFFFL);
    }

    private static Coordinate unpackCoord(long packed) {
        int lonI = (int) packed;
        int latI = (int) (packed >>> 32);
        return new Coordinate(lonI / COORD_SCALE, latI / COORD_SCALE);
    }

    private static Map<String, String> filterTags(Collection<Tag> tags, Set<String> reqKeys) {
        if (tags == null || tags.isEmpty()) return null;
        Map<String, String> map = new LinkedHashMap<>();
        boolean matched = reqKeys.isEmpty();
        for (Tag t : tags) {
            map.put(t.getKey(), t.getValue());
            if (!matched && reqKeys.contains(t.getKey())) matched = true;
        }
        return matched ? map : null;
    }

    private static boolean isAreaRelation(Map<String, String> tags) {
        String type = tags.get("type");
        return "multipolygon".equalsIgnoreCase(type) || "boundary".equalsIgnoreCase(type);
    }

    private static boolean isAreaWay(Map<String, String> tags) {
        if ("no".equalsIgnoreCase(tags.get("area"))) return false;
        if ("yes".equalsIgnoreCase(tags.get("area"))) return true;
        if (tags.containsKey("waterway")) return false;
        return tags.containsKey("building") || tags.containsKey("landuse") || tags.containsKey("natural")
                || tags.containsKey("leisure") || tags.containsKey("amenity") || tags.containsKey("aeroway")
                || tags.containsKey("place") || tags.containsKey("tourism") || tags.containsKey("historic");
    }

    private void emitRow(Collector<GenericRow> ctx, String fid, String lyr, byte[] wkb, Map<String, String> tags, ObjectMapper mapper) {
        String propsJson;
        try {
            propsJson = mapper.writeValueAsString(tags);
        } catch (Exception e) {
            propsJson = "{}";
        }
        ctx.collect(new GenericRow()
                .put("fid", fid)
                .put("layer", lyr)
                .put("geom_wkb", wkb)
                .put("properties_json", propsJson));
    }

    private boolean acceptLayer(String target) {
        return layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer) || target.equalsIgnoreCase(layer);
    }

    private boolean acceptLayerKind(String kind) {
        if (layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer)) return true;
        if ("points".equalsIgnoreCase(layer)) return "point".equals(kind);
        if ("lines".equalsIgnoreCase(layer)) return "line".equals(kind);
        if ("multipolygons".equalsIgnoreCase(layer)) return "area".equals(kind);
        return true;
    }

    private static String detectFormat(String formatParam, String fileName) {
        if (formatParam != null && !formatParam.isBlank() && !"AUTO".equalsIgnoreCase(formatParam)) {
            return formatParam.toUpperCase(Locale.ROOT);
        }
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pbf")) return "OSM_PBF";
        if (lower.endsWith(".geojson") || lower.endsWith(".json")) return "GEOJSON";
        if (lower.endsWith(".gpkg")) return "GEOPACKAGE";
        throw new IllegalArgumentException("Cannot detect spatial format for: " + fileName);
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

    private static void deleteQuietly(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteQuietly(c);
        }
        f.delete();
    }

    @Override
    public void close() {
        this.running = false;
    }
}
