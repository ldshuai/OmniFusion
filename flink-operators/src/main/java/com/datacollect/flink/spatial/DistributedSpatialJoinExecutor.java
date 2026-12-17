package com.datacollect.flink.spatial;

import com.datacollect.flink.GenericRow;
import static com.datacollect.flink.spatial.SpatialMatch.*;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichCoGroupFunction;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.api.java.tuple.Tuple2;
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

import java.util.*;

/**
 * 通用分布式空间关联算子（Flink Batch）：
 * Step 1: 严格同级 precision 左扩右单桶投射 (绝不跨级降级)
 * Step 2: 按 (geohash | equalKeys) 分区 CoGroup
 * Step 3: JTS PreparedGeometry 精确测距 + 可选归一化名称交集 + 综合打分
 * Step 4: 按 equalKeys 分组，调用 BipartiteMatcher 在连通分量内执行全局最优 1:1 消歧
 */
public final class DistributedSpatialJoinExecutor {
    private DistributedSpatialJoinExecutor() {}

    public static DataStream<GenericRow> execute(
            DataStream<GenericRow> leftStream,
            DataStream<GenericRow> rightStream,
            JoinSpec spec) {

        // Step 1A: 左流扩张精确求交多桶发射 (严格固定 gridPrecision)
        DataStream<Tuple2<String, GenericRow>> leftBucketed = leftStream
                .flatMap(new RichFlatMapFunction<GenericRow, Tuple2<String, GenericRow>>() {
                    @Override
                    public void flatMap(GenericRow row, Collector<Tuple2<String, GenericRow>> out) {
                        getRuntimeContext().getLongCounter("node." + spec.nodeId + ".in").add(1);
                        id(row, spec, true);
                        Geometry geom = geometry(row, spec, true);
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
                        getRuntimeContext().getLongCounter("node." + spec.nodeId + ".in").add(1);
                        id(row, spec, false);
                        Geometry geom = geometry(row, spec, false);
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

                        var geoms = rightList.stream().map(r -> geometry(r, spec, false)).toList();
                        for (var lt : lefts) {
                            String key = buildEqualKey(lt.f1, spec.equalKeyPairs, true);
                            compare(spec, lt.f1, rightList, geoms, edge -> out.collect(Tuple2.of(key, edge)));
                        }
                    }
                });

        // Step 4: 按 equalKeys 分组，在连通分量内执行全局最优 1:1 消歧
        DataStream<GenericRow> matches = candidates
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
                        for (var e : resolve(spec, all)) {
                            out.collect(output(spec, e.leftRow, e.rightRow, e));
                            outCounter.add(1L);
                        }
                    }
                }).name(spec.nodeId + ":bipartite-resolve");
        // 消歧后再按原始主键做反连接，未入选的候选也视为未匹配。不能按桶补行。
        if ("INNER".equals(spec.joinType)) return matches;
        var result = matches.union(unmatched(leftStream, matches, spec, true));
        return "FULL".equals(spec.joinType) ? result.union(unmatched(rightStream, matches, spec, false)) : result;
    }

    private static DataStream<GenericRow> unmatched(DataStream<GenericRow> source, DataStream<GenericRow> matches,
                                                     JoinSpec spec, boolean left) {
        String field = left ? "left_" + spec.leftIdField : "right_" + spec.rightIdField;
        return source.coGroup(matches).where(row -> id(row, spec, left)).equalTo(row -> str(row.get(field)))
                .window(GlobalWindows.create()).trigger(PurgingTrigger.of(new EndOfBatchTrigger()))
                .apply(new RichCoGroupFunction<GenericRow, GenericRow, GenericRow>() {
                    @Override
                    public void coGroup(Iterable<GenericRow> rows, Iterable<GenericRow> hits, Collector<GenericRow> out) {
                        if (hits.iterator().hasNext()) return;
                        for (GenericRow row : rows) {
                            GenericRow slim = slimRowForEdge(row, left ? spec.leftGeomField : spec.rightGeomField);
                            out.collect(output(spec, left ? slim : null, left ? null : slim, null));
                            getRuntimeContext().getLongCounter("node." + spec.nodeId + ".out").add(1);
                        }
                    }
                });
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
