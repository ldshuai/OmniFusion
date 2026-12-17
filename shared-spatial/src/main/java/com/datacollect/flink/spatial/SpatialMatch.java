package com.datacollect.flink.spatial;

import com.datacollect.flink.GenericRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;

import java.io.Serializable;
import java.util.*;
import java.util.function.Consumer;

/** 共用候选评分、消歧和输出约定。预览直接比较左右样本，正式作业先按网格分桶。 */
public final class SpatialMatch {
    private SpatialMatch() {}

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
        public final String joinType;
        public final List<String> columns = new ArrayList<>();

        public JoinSpec(String nodeId, String leftIdField, String rightIdField,
                        String leftGeomField, String rightGeomField, String distanceExpr,
                        int gridPrecision, String equalKeysCsv, String extraMatchMode, boolean oneToOne) {
            this(nodeId, leftIdField, rightIdField, leftGeomField, rightGeomField, distanceExpr,
                    gridPrecision, equalKeysCsv, extraMatchMode, oneToOne, "INNER");
        }

        public JoinSpec(String nodeId, String leftIdField, String rightIdField,
                        String leftGeomField, String rightGeomField, String distanceExpr,
                        int gridPrecision, String equalKeysCsv, String extraMatchMode, boolean oneToOne, String joinType) {
            this.joinType = joinType.toUpperCase(Locale.ROOT);
            if (!Set.of("INNER","LEFT","FULL").contains(this.joinType))
                throw new IllegalArgumentException("未知空间连接类型 " + joinType);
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

    public static List<BipartiteMatcher.CandidateEdge> dedupOnly(List<BipartiteMatcher.CandidateEdge> edges) {
        Map<String, BipartiteMatcher.CandidateEdge> map = new LinkedHashMap<>();
        for (BipartiteMatcher.CandidateEdge e : edges) {
            String k = e.leftId + "\u0000" + e.rightId;
            BipartiteMatcher.CandidateEdge prev = map.get(k);
            if (prev == null || BipartiteMatcher.EDGE_ORDER.compare(e, prev) < 0) map.put(k, e);
        }
        return new ArrayList<>(map.values());
    }

    public static double computeScore(GenericRow l, GenericRow r, double distM, double maxDist) {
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

    public static void addNorm(Set<String> out, Object raw) {
        if (raw == null) return;
        String norm = normalizeName(raw.toString());
        if (!norm.isEmpty()) out.add(norm);
    }

    public static String normalizeName(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    public static String firstIntersection(Set<String> a, Set<String> b) {
        for (String s : a) {
            if (b.contains(s)) return s;
        }
        return null;
    }

    public static double resolveDistance(GenericRow row, String distanceExpr) {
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

    public static List<String[]> parseKeyPairs(String csv) {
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

    public static String buildEqualKey(GenericRow row, List<String[]> pairs, boolean isLeft) {
        if (pairs.isEmpty()) return "ALL";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(str(row.get(pairs.get(i)[isLeft ? 0 : 1])));
        }
        return sb.toString();
    }

    public static GenericRow slimRowForEdge(GenericRow row, String geomField) {
        GenericRow slim = new GenericRow();
        for (var e : row.getFields().entrySet()) {
            String k = e.getKey();
            if (k.equals(geomField) || k.equals("aliases") || e.getValue() instanceof byte[]) continue;
            slim.put(k, e.getValue());
        }
        return slim;
    }

    public static byte[] toWkb(Object v) {
        if (v instanceof byte[] b) return b;
        if (v instanceof String s) return JtsSpatialFunctions.hexToBytes(s.startsWith("\\x") ? s.substring(2) : s);
        return null;
    }

    public static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    public static String id(GenericRow row, JoinSpec spec, boolean left) {
        String field = left ? spec.leftIdField : spec.rightIdField;
        String key = str(row.get(field));
        if (key.isBlank()) throw new IllegalArgumentException("空间关联主键缺失 " + field);
        return key;
    }

    public static Geometry geometry(GenericRow row, JoinSpec spec, boolean left) {
        String field = left ? spec.leftGeomField : spec.rightGeomField;
        if (!row.getFields().containsKey(field)) throw new IllegalArgumentException("缺少几何字段 " + field);
        return JtsSpatialFunctions.readWkb(toWkb(row.get(field)));
    }

    public static void compare(JoinSpec spec, GenericRow left, List<GenericRow> rights, List<Geometry> geoms,
                               Consumer<BipartiteMatcher.CandidateEdge> emit) {
        Geometry geom = geometry(left, spec, true);
        if (geom == null || geom.isEmpty()) return;
        var prep = PreparedGeometryFactory.prepare(geom);
        double limit = resolveDistance(left, spec.distanceExpr);
        Set<String> names = "NORMALIZED_NAME_INTERSECT".equals(spec.extraMatchMode) ? extractNormalizedNames(left) : null;
        String key = buildEqualKey(left, spec.equalKeyPairs, true);
        for (int i = 0; i < rights.size(); i++) {
            GenericRow right = rights.get(i);
            if (!key.equals(buildEqualKey(right, spec.equalKeyPairs, false))) continue;
            Geometry other = geoms.get(i);
            if (other == null || other.isEmpty()) continue;
            String name = names == null ? "" : firstIntersection(names, extractNormalizedNames(right));
            if (name == null) continue;
            double distance = JtsSpatialFunctions.geometryDistanceMeters(prep, geom, other);
            if (distance > limit) continue;
            emit.accept(new BipartiteMatcher.CandidateEdge(id(left,spec,true), id(right,spec,false),
                    computeScore(left,right,distance,limit), distance, name,
                    slimRowForEdge(left,spec.leftGeomField), slimRowForEdge(right,spec.rightGeomField)));
        }
    }

    public static List<BipartiteMatcher.CandidateEdge> resolve(JoinSpec spec, List<BipartiteMatcher.CandidateEdge> edges) {
        var unique = dedupOnly(edges);
        return spec.oneToOne ? BipartiteMatcher.resolveOneToOne(unique) : unique;
    }

    public static GenericRow output(JoinSpec spec, GenericRow left, GenericRow right, BipartiteMatcher.CandidateEdge edge) {
        GenericRow row = new GenericRow();
        for (String column : spec.columns) row.put(column, null);
        if (left != null) left.getFields().forEach((k,v) -> row.put("left_" + k,v));
        if (right != null) right.getFields().forEach((k,v) -> row.put("right_" + k,v));
        return row.put("distance_meters", edge == null ? null : edge.distanceMeters)
                .put("match_score", edge == null ? null : edge.score)
                .put("matched_name", edge == null ? null : edge.matchedName);
    }
}
