package com.datacollect.flink.spatial;

import com.datacollect.flink.GenericRow;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.*;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SpatialOperatorsTest {
    private static final GeometryFactory GF = new GeometryFactory(new PrecisionModel(), 4326);

    @Test
    void testValidateAndFixSelfIntersectingBowtiePolygon() {
        // 构造蝴蝶结自相交多边形
        Polygon bowtie = GF.createPolygon(new Coordinate[]{
                new Coordinate(119.0, 26.0),
                new Coordinate(119.1, 26.1),
                new Coordinate(119.1, 26.0),
                new Coordinate(119.0, 26.1),
                new Coordinate(119.0, 26.0)
        });
        assertFalse(bowtie.isValid(), "Initial bowtie polygon must be invalid");

        byte[] rawWkb = JtsSpatialFunctions.writeWkb(bowtie);
        var noFix = JtsSpatialFunctions.validateAndFix(rawWkb, false);
        assertFalse(noFix.valid());

        var fixed = JtsSpatialFunctions.validateAndFix(rawWkb, true);
        assertTrue(fixed.valid(), "GeometryFixer must repair bowtie polygon");
        assertNotNull(fixed.wkb());
        Geometry repaired = JtsSpatialFunctions.readWkb(fixed.wkb());
        assertTrue(repaired.isValid() && !repaired.isEmpty());
    }

    @Test
    void testSpatialSimplifyReducesVerticesPreservingTopologyAndRowIsOneToOne() {
        // 构造 360 个顶点的圆形多边形
        int n = 360;
        Coordinate[] ring = new Coordinate[n + 1];
        for (int i = 0; i < n; i++) {
            double rad = 2.0 * Math.PI * i / n;
            ring[i] = new Coordinate(120.15 + 0.05 * Math.cos(rad), 30.25 + 0.05 * Math.sin(rad));
        }
        ring[n] = ring[0];
        Polygon circle = GF.createPolygon(ring);
        byte[] origWkb = JtsSpatialFunctions.writeWkb(circle);

        byte[] simpWkb = JtsSpatialFunctions.simplifyTopologyPreserving(origWkb, 0.002);
        Geometry simp = JtsSpatialFunctions.readWkb(simpWkb);
        assertTrue(simp.isValid() && !simp.isEmpty());
        assertTrue(simp.getNumPoints() < circle.getNumPoints() / 4,
                "Simplified vertex count should drop dramatically, got " + simp.getNumPoints());

        // 同行双几何模拟
        GenericRow row = new GenericRow()
                .put("geom", origWkb)
                .put("geom_simplified", simpWkb);
        assertEquals(circle.getNumPoints(), JtsSpatialFunctions.readWkb((byte[]) row.get("geom")).getNumPoints());
        assertEquals(simp.getNumPoints(), JtsSpatialFunctions.readWkb((byte[]) row.get("geom_simplified")).getNumPoints());

        // 点要素原样返回
        byte[] ptWkb = JtsSpatialFunctions.makePointWkb(119.3, 26.08);
        assertArrayEquals(ptWkb, JtsSpatialFunctions.simplifyTopologyPreserving(ptWkb, 0.002));
    }

    @Test
    void testSpatialJoinHugePolygonOver3000GeoHash5CellsNeverDowngradesAndMatchesInteriorAndBoundaryPoints() {
        // 4.0° x 2.5° 超大区域 (在北纬 30° 覆盖超过 3,000 个 5 位 GeoHash 格)
        Polygon hugePoly = GF.createPolygon(new Coordinate[]{
                new Coordinate(100.0, 29.0),
                new Coordinate(104.0, 29.0),
                new Coordinate(104.0, 31.5),
                new Coordinate(100.0, 31.5),
                new Coordinate(100.0, 29.0)
        });
        Set<String> leftCells = GeoHashGridBucketer.coverGeometryExpanded(hugePoly, 500.0, 5);
        assertTrue(leftCells.size() > 3000, "Huge polygon must cover > 3,000 GeoHash-5 cells, got " + leftCells.size());
        assertTrue(leftCells.stream().allMatch(c -> c.length() == 5),
                "All GeoHash keys MUST remain exact precision 5 (no downgrade to 4)");

        // 内部点单桶发射 5 位键必须 100% 命中左流集合
        String interiorKey = GeoHashGridBucketer.coverPoint(102.1234, 30.4567, 5);
        assertEquals(5, interiorKey.length());
        assertTrue(leftCells.contains(interiorKey), "Interior point must hit same 5-char GeoHash key");

        // 跨边界外侧 50 米邻近点（~0.00045° 外）在 500 米缓冲下也必须命中
        String nearOutsideKey = GeoHashGridBucketer.coverPoint(104.00045, 30.2, 5);
        assertTrue(leftCells.contains(nearOutsideKey), "50m cross-boundary point must be covered by expanded left buckets");
    }

    @Test
    void testBipartiteMatcherDoesNotLoseSecondBestMatchInCounterexample() {
        // 经典反例：(O1,G1)=95, (O2,G1)=90, (O2,G2)=88
        // 两轮串联 ROW_NUMBER=1 会误丢 (O2,G2)，连通分量二分图匹配必须同时保留 (O1,G1) 与 (O2,G2)
        GenericRow o1 = new GenericRow().put("id", "O1");
        GenericRow o2 = new GenericRow().put("id", "O2");
        GenericRow g1 = new GenericRow().put("id", "G1");
        GenericRow g2 = new GenericRow().put("id", "G2");

        List<BipartiteMatcher.CandidateEdge> edges = List.of(
                new BipartiteMatcher.CandidateEdge("O1", "G1", 95.0, 10.0, "西湖", o1, g1),
                new BipartiteMatcher.CandidateEdge("O2", "G1", 90.0, 20.0, "西湖", o2, g1),
                new BipartiteMatcher.CandidateEdge("O2", "G2", 88.0, 30.0, "西湖景区", o2, g2)
        );

        List<BipartiteMatcher.CandidateEdge> resolved = BipartiteMatcher.resolveOneToOne(edges);
        assertEquals(2, resolved.size(), "Both (O1,G1) and (O2,G2) must be preserved");
        Set<String> pairs = resolved.stream()
                .map(e -> e.leftId + "->" + e.rightId)
                .collect(Collectors.toSet());
        assertEquals(Set.of("O1->G1", "O2->G2"), pairs);
    }
}
