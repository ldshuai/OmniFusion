package com.datacollect.flink.spatial;

import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.operation.distance.DistanceOp;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

/**
 * 通用 JTS 空间计算工具（Flink 与本地预览双端共用）。
 */
public final class JtsSpatialFunctions {
    private static final GeometryFactory GEOM_FACTORY = new GeometryFactory(new PrecisionModel(), 4326);
    private static final double EARTH_RADIUS_M = 6_371_008.8;

    private JtsSpatialFunctions() {}

    public record ValidationOutcome(byte[] wkb, boolean valid, String geomKind) {}

    public static byte[] makePointWkb(Double lon, Double lat) {
        if (lon == null || lat == null || Double.isNaN(lon) || Double.isNaN(lat)
                || Double.isInfinite(lon) || Double.isInfinite(lat)) {
            return null;
        }
        if (lon < -180.0 || lon > 180.0 || lat < -90.0 || lat > 90.0) {
            return null;
        }
        Point pt = GEOM_FACTORY.createPoint(new Coordinate(lon, lat));
        return new WKBWriter(2, false).write(pt);
    }

    public static Geometry readWkb(byte[] wkb) {
        if (wkb == null || wkb.length == 0) return null;
        try {
            Geometry g = new WKBReader(GEOM_FACTORY).read(wkb);
            if (g != null) g.setSRID(4326);
            return g;
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] writeWkb(Geometry geom) {
        if (geom == null || geom.isEmpty()) return null;
        return new WKBWriter(2, false).write(geom);
    }

    public static ValidationOutcome validateAndFix(byte[] wkb, boolean autoFix) {
        Geometry g = readWkb(wkb);
        if (g == null || g.isEmpty()) {
            return new ValidationOutcome(null, false, "unknown");
        }
        if (!g.isValid() && autoFix) {
            try {
                Geometry fixed = GeometryFixer.fix(g);
                if (fixed != null && !fixed.isEmpty()) {
                    g = fixed;
                }
            } catch (Exception ignored) {
                // keep original invalid state
            }
        }
        boolean valid = !g.isEmpty() && g.isValid();
        return new ValidationOutcome(valid ? writeWkb(g) : wkb, valid, geometryKind(g));
    }

    /**
     * 保拓扑抽稀：Point 或顶点数 <= 4 原样零拷贝返回；线/面调用 TopologyPreservingSimplifier。
     */
    public static byte[] simplifyTopologyPreserving(byte[] wkb, double tolerance) {
        if (wkb == null || wkb.length == 0 || tolerance <= 0.0) return wkb;
        Geometry g = readWkb(wkb);
        if (g == null || g.isEmpty()) return wkb;
        if (g instanceof Point || g instanceof MultiPoint || g.getNumPoints() <= 4) {
            return wkb;
        }
        Geometry simplified = TopologyPreservingSimplifier.simplify(g, tolerance);
        if (simplified == null || simplified.isEmpty() || !simplified.isValid()) {
            return wkb;
        }
        return writeWkb(simplified);
    }

    public static double geometryDistanceMeters(PreparedGeometry prepLeft, Geometry left, Geometry right) {
        if (left == null || right == null || left.isEmpty() || right.isEmpty()) {
            return Double.POSITIVE_INFINITY;
        }
        if (prepLeft != null && prepLeft.intersects(right)) {
            return 0.0;
        }
        if (prepLeft == null && left.intersects(right)) {
            return 0.0;
        }
        Coordinate[] pair = DistanceOp.nearestPoints(left, right);
        if (pair == null || pair.length < 2) {
            return Double.POSITIVE_INFINITY;
        }
        return haversineMeters(pair[0].x, pair[0].y, pair[1].x, pair[1].y);
    }

    public static double haversineMeters(double lon1, double lat1, double lon2, double lat2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_M * c;
    }

    public static double[] envelopeBounds(byte[] wkb) {
        Geometry g = readWkb(wkb);
        if (g == null || g.isEmpty()) return null;
        Envelope env = g.getEnvelopeInternal();
        return new double[]{env.getMinX(), env.getMinY(), env.getMaxX(), env.getMaxY()};
    }

    public static String geometryKind(Geometry g) {
        if (g == null) return "unknown";
        String t = g.getGeometryType();
        if (t.contains("Polygon")) return "area";
        if (t.contains("Line")) return "line";
        return "point";
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || hex.isBlank() || hex.length() % 2 != 0) return null;
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return null;
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
