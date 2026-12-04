package com.datacollect.flink.spatial;

import com.datacollect.flink.GenericRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichCoGroupFunction;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.api.java.tuple.Tuple3;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.functions.windowing.ProcessWindowFunction;
import org.apache.flink.streaming.api.windowing.assigners.GlobalWindows;
import org.apache.flink.streaming.api.windowing.triggers.PurgingTrigger;
import org.apache.flink.streaming.api.windowing.triggers.Trigger;
import org.apache.flink.streaming.api.windowing.triggers.TriggerResult;
import org.apache.flink.streaming.api.windowing.windows.GlobalWindow;
import org.apache.flink.util.Collector;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.util.*;

/**
 * 通用分布式空间关联算子（Flink Batch）：
 * Step 1: 严格同级 precision 左扩右单桶投射 (绝不跨级降级)
 * Step 2: 按 (geohash | equalKeys) 分区 CoGroup
 * Step 3: JTS PreparedGeometry 精确测距 + 可选归一化名称交集 + 综合打分
 * Step 4: 按 equalKeys 分组，调用 BipartiteMatcher 在连通分量内执行全局最优 1:1 消歧
 */
public final class DistributedSpatialJoinExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(DistributedSpatialJoinExecutor.class);
    private DistributedSpatialJoinExecutor() {}

    public static final class JoinSpec implements Serializable {
        private static final long serialVersionUID = 1L;
        public final String nodeId;
        public final String leftIdField;
        public final String rightIdField;
        public final String leftGeomField;
        public final String rightGeomField;
        public final String distanceExpr;
        public final int gridPrecision;
        public final List<String[]> equalKeyPairs;
        public final String extraMatchMode;
        public final boolean oneToOne;

        public JoinSpec(String nodeId, String leftIdField, String rightIdField,
                        String leftGeomField, String rightGeomField, String distanceExpr,
                        int gridPrecision, String equalKeysCsv, String extraMatchMode, boolean oneToOne) {
            this.nodeId = nodeId;
            this.leftIdField = leftIdField;
            this.rightIdField = rightIdField;
            this.leftGeomField = leftGeomField;
            this.rightGeomField = rightGeomField;
            this.distanceExpr = distanceExpr;
            this.gridPrecision = gridPrecision > 0 ? gridPrecision : 5;
            this.equalKeyPairs = parseKeyPairs(equalKeysCsv);
            this.extraMatchMode = extraMatchMode != null ? extraMatchMode.toUpperCase(Locale.ROOT) : "NONE";
            this.oneToOne = oneToOne;
        }
    }

    public static DataStream<GenericRow> execute(
            DataStream<GenericRow> leftStream,
            DataStream<GenericRow> rightStream,
            JoinSpec spec) {

        // Step 1A: 左流扩张精确求交多桶发射 (严格固定 gridPrecision)
        DataStream<Tuple2<String, GenericRow>> leftBucketed = leftStream
                .flatMap(new RichFlatMapFunction<GenericRow, Tuple2<String, GenericRow>>() {
                    @Override
                    public void flatMap(GenericRow row, Collector<Tuple2<String, GenericRow>> out) {
                        byte[] wkb = toWkb(row.get(spec.leftGeomField));
                        Geometry geom = JtsSpatialFunctions.readWkb(wkb);
                        if (geom == null || geom.isEmpty()) return;
                        double dist = resolveDistance(row, spec.distanceExpr);
                        String eqVal = buildEqualKey(row, spec.equalKeyPairs, true);
                        Set<String> cells = GeoHashGridBucketer.coverGeometryExpanded(geom, dist, spec.gridPrecision);
                        for (String cell : cells) {
                            out.collect(Tuple2.of(cell + "|" + eqVal, row));
                        }
                    }
                }).name(spec.nodeId + ":left-bucket");

        // Step 1B: 右流单点单桶发射 (同级 gridPrecision，零膨胀)
        DataStream<Tuple2<String, GenericRow>> rightBucketed = rightStream
                .flatMap(new RichFlatMapFunction<GenericRow, Tuple2<String, GenericRow>>() {
                    @Override
                    public void flatMap(GenericRow row, Collector<Tuple2<String, GenericRow>> out) {
                        byte[] wkb = toWkb(row.get(spec.rightGeomField));
                        Geometry geom = JtsSpatialFunctions.readWkb(wkb);
                        if (geom == null || geom.isEmpty()) return;
                        String eqVal = buildEqualKey(row, spec.equalKeyPairs, false);
                        if (geom instanceof Point pt) {
                            String cell = GeoHashGridBucketer.coverPoint(pt.getX(), pt.getY(), spec.gridPrecision);
                            out.collect(Tuple2.of(cell + "|" + eqVal, row));
                        } else {
                            Set<String> cells = GeoHashGridBucketer.coverGeometryExpanded(geom, 0.0, spec.gridPrecision);
                            for (String cell : cells) {
                                out.collect(Tuple2.of(cell + "|" + eqVal, row));
                            }
                        }
                    }
                }).name(spec.nodeId + ":right-bucket");

        // Step 2 & 3: CoGroup 分区连接 + JTS 精确球面测距 + 名称交集与打分
        DataStream<Tuple2<String, BipartiteMatcher.CandidateEdge>> candidates = leftBucketed
                .coGroup(rightBucketed)
                .where(t -> t.f0)
                .equalTo(t -> t.f0)
                .window(GlobalWindows.create())
                .trigger(PurgingTrigger.of(new EndOfBatchTrigger()))
                .apply(new RichCoGroupFunction<Tuple2<String, GenericRow>, Tuple2<String, GenericRow>, Tuple2<String, BipartiteMatcher.CandidateEdge>>() {
                    @Override
                    public void coGroup(Iterable<Tuple2<String, GenericRow>> lefts,
                                        Iterable<Tuple2<String, GenericRow>> rights,
                                        Collector<Tuple2<String, BipartiteMatcher.CandidateEdge>> out) {
                        List<GenericRow> rightList = new ArrayList<>();
                        for (Tuple2<String, GenericRow> r : rights) rightList.add(r.f1);
                        if (rightList.isEmpty()) return;

                        List<Geometry> rightGeoms = new ArrayList<>(rightList.size());
                        List<Set<String>> rightNameSets = "NORMALIZED_NAME_INTERSECT".equals(spec.extraMatchMode)
                                ? new ArrayList<>(rightList.size()) : null;
                        for (GenericRow r : rightList) {
                            rightGeoms.add(JtsSpatialFunctions.readWkb(toWkb(r.get(spec.rightGeomField))));
                            if (rightNameSets != null) rightNameSets.add(extractNormalizedNames(r));
                        }

                        for (Tuple2<String, GenericRow> lt : lefts) {
                            GenericRow leftRow = lt.f1;
                            Geometry leftGeom = JtsSpatialFunctions.readWkb(toWkb(leftRow.get(spec.leftGeomField)));
                            if (leftGeom == null || leftGeom.isEmpty()) continue;
                            PreparedGeometry prepLeft = PreparedGeometryFactory.prepare(leftGeom);
                            double maxDist = resolveDistance(leftRow, spec.distanceExpr);
                            String leftId = str(leftRow.get(spec.leftIdField));
                            String eqKey = buildEqualKey(leftRow, spec.equalKeyPairs, true);
                            Set<String> leftNames = rightNameSets != null ? extractNormalizedNames(leftRow) : null;

                            for (int i = 0; i < rightList.size(); i++) {
                                GenericRow rightRow = rightList.get(i);
                                Geometry rightGeom = rightGeoms.get(i);
                                if (rightGeom == null || rightGeom.isEmpty()) continue;

                                String matchedName = "";
                                if (leftNames != null) {
                                    matchedName = firstIntersection(leftNames, rightNameSets.get(i));
                                    if (matchedName == null) continue;
                                }

                                double distM = JtsSpatialFunctions.geometryDistanceMeters(prepLeft, leftGeom, rightGeom);
                                if (distM > maxDist) continue;

                                double score = computeScore(leftRow, rightRow, distM, maxDist);
                                String rightId = str(rightRow.get(spec.rightIdField));
                                double lon = leftGeom.getCoordinate().x;
                                String macroRegion = (lon < -20.0 || lon > 165.0) ? "AMERICAS" : "EURASIA";
                                String step4Key = eqKey + "|" + macroRegion;
                                out.collect(Tuple2.of(step4Key, new BipartiteMatcher.CandidateEdge(
                                        leftId, rightId, score, distM, matchedName,
                                        slimRowForEdge(leftRow, spec.leftGeomField),
                                        slimRowForEdge(rightRow, spec.rightGeomField))));
                            }
                        }
                    }
                });

        // Step 4: 按 equalKeys 分组，在连通分量内执行全局最优 1:1 消歧
        return candidates
                .keyBy(t -> t.f0)
                .window(GlobalWindows.create())
                .trigger(PurgingTrigger.of(new EndOfBatchTrigger()))
                .process(new ProcessWindowFunction<Tuple2<String, BipartiteMatcher.CandidateEdge>, GenericRow, String, GlobalWindow>() {
                    private transient LongCounter outCounter;

                    @Override
                    public void open(Configuration parameters) {
                        this.outCounter = getRuntimeContext().getLongCounter("node." + spec.nodeId + ".out");
                    }

                    @Override
                    public void process(String key, Context context, Iterable<Tuple2<String, BipartiteMatcher.CandidateEdge>> elements, Collector<GenericRow> out) {
                        List<BipartiteMatcher.CandidateEdge> all = new ArrayList<>();
                        for (Tuple2<String, BipartiteMatcher.CandidateEdge> t : elements) all.add(t.f1);
                        Runtime rt = Runtime.getRuntime();
                        long heapBeforeMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                        long heapMaxMb = rt.maxMemory() / (1024 * 1024);
                        List<BipartiteMatcher.CandidateEdge> resolved = spec.oneToOne
                                ? BipartiteMatcher.resolveOneToOne(all)
                                : dedupOnly(all);
                        long heapAfterMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                        LOG.info("[SpatialJoin-Step4] groupKey={}, candidateEdgeCount={}, resolvedCount={}, heapUsedMB(before={}, after={}, max={})",
                                key, all.size(), resolved.size(), heapBeforeMb, heapAfterMb, heapMaxMb);
                        for (BipartiteMatcher.CandidateEdge e : resolved) {
                            GenericRow merged = new GenericRow();
                            for (var entry : e.leftRow.getFields().entrySet()) {
                                merged.put("left_" + entry.getKey(), entry.getValue());
                            }
                            for (var entry : e.rightRow.getFields().entrySet()) {
                                merged.put("right_" + entry.getKey(), entry.getValue());
                            }
                            merged.put("distance_meters", e.distanceMeters);
                            merged.put("match_score", e.score);
                            merged.put("matched_name", e.matchedName);
                            out.collect(merged);
                            outCounter.add(1L);
                        }
                    }
                }).name(spec.nodeId + ":bipartite-resolve");
    }

    private static List<BipartiteMatcher.CandidateEdge> dedupOnly(List<BipartiteMatcher.CandidateEdge> edges) {
        Map<String, BipartiteMatcher.CandidateEdge> map = new LinkedHashMap<>();
        for (BipartiteMatcher.CandidateEdge e : edges) {
            String k = e.leftId + "\u0000" + e.rightId;
            BipartiteMatcher.CandidateEdge prev = map.get(k);
            if (prev == null || BipartiteMatcher.EDGE_ORDER.compare(e, prev) < 0) map.put(k, e);
        }
        return new ArrayList<>(map.values());
    }

    private static double computeScore(GenericRow l, GenericRow r, double distM, double maxDist) {
        String lZh = normalizeName(str(l.get("name_zh")));
        String rZh = normalizeName(str(r.get("name_zh")));
        double nameScore = (!lZh.isEmpty() && lZh.equals(rZh)) ? 50.0 : 30.0;
        String lCat = str(l.get("category_code"));
        String rCat = str(r.get("category_code"));
        double catScore = (!lCat.isEmpty() && lCat.equals(rCat)) ? 20.0 : 0.0;
        double distFactor = maxDist <= 0.0 ? 1.0 : Math.max(0.0, 1.0 - (distM / maxDist));
        return Math.round((nameScore + catScore + 30.0 * distFactor) * 100.0) / 100.0;
    }

    public static Set<String> extractNormalizedNames(GenericRow row) {
        Set<String> names = new LinkedHashSet<>();
        addNorm(names, row.get("name_zh"));
        addNorm(names, row.get("primary_name"));
        addNorm(names, row.get("display_name"));
        addNorm(names, row.get("name"));
        Object aliases = row.get("aliases");
        if (aliases instanceof Collection<?> col) {
            for (Object item : col) addNorm(names, item);
        } else if (aliases instanceof String s && s.trim().startsWith("[")) {
            try {
                JsonNode arr = new ObjectMapper().readTree(s);
                if (arr.isArray()) {
                    for (JsonNode n : arr) addNorm(names, n.asText());
                }
            } catch (Exception ignored) {}
        }
        return names;
    }

    private static void addNorm(Set<String> out, Object raw) {
        if (raw == null) return;
        String norm = normalizeName(raw.toString());
        if (!norm.isEmpty()) out.add(norm);
    }

    private static String normalizeName(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String firstIntersection(Set<String> a, Set<String> b) {
        for (String s : a) {
            if (b.contains(s)) return s;
        }
        return null;
    }

    private static double resolveDistance(GenericRow row, String distanceExpr) {
        if (distanceExpr == null || distanceExpr.isBlank()) return 500.0;
        try {
            return Double.parseDouble(distanceExpr.trim());
        } catch (NumberFormatException ignored) {
            Object v = row.get(distanceExpr.trim());
            if (v instanceof Number n) return n.doubleValue();
            if (v != null) {
                try { return Double.parseDouble(v.toString()); } catch (Exception e) { return 500.0; }
            }
            return 500.0;
        }
    }

    private static List<String[]> parseKeyPairs(String csv) {
        List<String[]> pairs = new ArrayList<>();
        if (csv == null || csv.isBlank()) return pairs;
        for (String item : csv.split(",")) {
            if (item.isBlank()) continue;
            String[] kv = item.split("=", 2);
            String l = kv[0].trim();
            String r = kv.length > 1 ? kv[1].trim() : l;
            if (!l.isEmpty()) pairs.add(new String[]{l, r});
        }
        return pairs;
    }

    private static String buildEqualKey(GenericRow row, List<String[]> pairs, boolean isLeft) {
        if (pairs.isEmpty()) return "ALL";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(str(row.get(pairs.get(i)[isLeft ? 0 : 1])));
        }
        return sb.toString();
    }

    private static GenericRow slimRowForEdge(GenericRow row, String geomField) {
        GenericRow slim = new GenericRow();
        for (var e : row.getFields().entrySet()) {
            String k = e.getKey();
            if (k.equals(geomField) || k.equals("aliases") || e.getValue() instanceof byte[]) continue;
            slim.put(k, e.getValue());
        }
        return slim;
    }

    private static byte[] toWkb(Object v) {
        if (v instanceof byte[] b) return b;
        if (v instanceof String s) return JtsSpatialFunctions.hexToBytes(s);
        return null;
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    /**
     * Batch 模式下在 EOF 时触发一次 GlobalWindow。
     */
    private static final class EndOfBatchTrigger extends Trigger<Object, GlobalWindow> {
        private static final long serialVersionUID = 1L;
        @Override public TriggerResult onElement(Object element, long timestamp, GlobalWindow window, TriggerContext ctx) {
            ctx.registerEventTimeTimer(Long.MAX_VALUE);
            return TriggerResult.CONTINUE;
        }
        @Override public TriggerResult onProcessingTime(long time, GlobalWindow window, TriggerContext ctx) { return TriggerResult.CONTINUE; }
        @Override public TriggerResult onEventTime(long time, GlobalWindow window, TriggerContext ctx) { return TriggerResult.FIRE; }
        @Override public void clear(GlobalWindow window, TriggerContext ctx) {}
    }
}
