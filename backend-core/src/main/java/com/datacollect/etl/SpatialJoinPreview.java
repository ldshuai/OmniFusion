package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.flink.GenericRow;
import com.datacollect.flink.spatial.BipartiteMatcher.CandidateEdge;
import com.datacollect.flink.spatial.SpatialMatch.*;

import java.sql.*;
import java.util.*;
import static com.datacollect.flink.spatial.SpatialMatch.*;

final class SpatialJoinPreview {
    private SpatialJoinPreview() {}

    static void run(Connection conn, String leftTable, String rightTable, String target,
                    Map<String,Object> p, StringBuilder log, Map<String,Object> metrics) throws SQLException {
        var spec = new JoinSpec(target, text(p,"leftIdField","id"), text(p,"rightIdField","id"),
                text(p,"leftGeomField","geom_simplified"), text(p,"rightGeomField","geom_simplified"),
                text(p,"distanceExpr","500"), 5, text(p,"equalKeys",""), text(p,"extraMatchMode","NONE"),
                Boolean.parseBoolean(text(p,"oneToOne","true")), text(p,"joinType","INNER"));
        var types = new LinkedHashMap<String,String>();
        var left = sample(conn,leftTable,spec,true,types);
        var right = sample(conn,rightTable,spec,false,types);
        metrics.put("leftRows",left.size());
        metrics.put("rightRows",right.size());
        metrics.put("sampleLimit",500);
        metrics.put("joinType",spec.joinType);
        metrics.put("oneToOne",spec.oneToOne);
        log.append("空间采样 左侧 ").append(left.size()).append(" 行，右侧 ").append(right.size())
                .append(" 行，每侧最多 500 行，").append(spec.joinType)
                .append(spec.oneToOne ? " 一对一消歧" : " 保留全部匹配").append("\n");
        types.put("distance_meters","DOUBLE");
        types.put("match_score","DOUBLE");
        types.put("matched_name","VARCHAR");
        spec.columns.addAll(types.keySet());
        var geoms = right.stream().map(r -> geometry(r,spec,false)).toList();
        var edges = new ArrayList<CandidateEdge>();
        for (var row : left) compare(spec,row,right,geoms,edges::add);
        Set<String> usedLeft = new HashSet<>(), usedRight = new HashSet<>();
        try (var dest = new DuckRows(conn,target)) {
            dest.create(types);
            for (var edge : resolve(spec,edges)) {
                usedLeft.add(edge.leftId);
                usedRight.add(edge.rightId);
                dest.accept(output(spec,edge.leftRow,edge.rightRow,edge).getFields());
            }
            if (!"INNER".equals(spec.joinType)) for (var row : left) {
                if (!usedLeft.contains(id(row,spec,true)))
                    dest.accept(output(spec,slimRowForEdge(row,spec.leftGeomField),null,null).getFields());
            }
            if ("FULL".equals(spec.joinType)) for (var row : right) {
                if (!usedRight.contains(id(row,spec,false)))
                    dest.accept(output(spec,null,slimRowForEdge(row,spec.rightGeomField),null).getFields());
            }
        }
    }

    private static List<GenericRow> sample(Connection conn, String table, JoinSpec spec, boolean left,
                                           Map<String,String> types) throws SQLException {
        var rows = new ArrayList<GenericRow>();
        try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT * FROM " + table + " LIMIT 500")) {
            var md = rs.getMetaData();
            var schema = DuckRows.schema(md);
            String geom = left ? spec.leftGeomField : spec.rightGeomField;
            if (!schema.containsKey(geom)) throw new BusinessException((left ? "左侧" : "右侧") + "缺少几何字段 " + geom);
            schema.forEach((k,v) -> {
                if (!k.equals(geom) && !k.equals("aliases") && !v.equals("BLOB"))
                    types.put((left ? "left_" : "right_") + k,v);
            });
            while (rs.next()) {
                GenericRow row = new GenericRow(DuckRows.row(rs,md));
                id(row,spec,left);
                rows.add(row);
            }
        }
        return rows;
    }

    private static String text(Map<String,Object> p, String name, String fallback) {
        return Objects.toString(p.get(name),fallback).trim();
    }
}
