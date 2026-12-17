package com.datacollect.flink.spatial;

import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 严格同级精度 GeoHash 空间分桶器。
 * 核心不变量：左右两流必须始终发射相同 precision 长度的 GeoHash 键，严禁单侧降级缩短键长。
 * 对线和多边形按纬度扫描线 + PreparedGeometry 精确预筛，消除空白格而不破坏等值键。
 */
public final class GeoHashGridBucketer {
    private static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";
    private static final double METERS_PER_DEG_LAT = 111_195.0;
    private static final GeometryFactory GF = new GeometryFactory(new PrecisionModel(), 4326);

    private GeoHashGridBucketer() {}

    public static String encode(double lon, double lat, int precision) {
        double minLon = -180.0, maxLon = 180.0;
        double minLat = -90.0, maxLat = 90.0;
        boolean isLon = true;
        int bit = 0;
        int ch = 0;
        StringBuilder sb = new StringBuilder(precision);
        while (sb.length() < precision) {
            if (isLon) {
                double mid = (minLon + maxLon) * 0.5;
                if (lon >= mid) {
                    ch = (ch << 1) | 1;
                    minLon = mid;
                } else {
                    ch = (ch << 1);
                    maxLon = mid;
                }
            } else {
                double mid = (minLat + maxLat) * 0.5;
                if (lat >= mid) {
                    ch = (ch << 1) | 1;
                    minLat = mid;
                } else {
                    ch = (ch << 1);
                    maxLat = mid;
                }
            }
            isLon = !isLon;
            if (++bit == 5) {
                sb.append(BASE32.charAt(ch));
                bit = 0;
                ch = 0;
            }
        }
        return sb.toString();
    }

    public static double[] cellStepSizes(int precision) {
        int totalBits = precision * 5;
        int lonBits = (totalBits + 1) / 2;
        int latBits = totalBits / 2;
        return new double[]{360.0 / (1L << lonBits), 180.0 / (1L << latBits)};
    }

    /**
     * 右流单点单桶发射：零复制膨胀。
     */
    public static String coverPoint(double lon, double lat, int precision) {
        return encode(clampLon(lon), clampLat(lat), precision);
    }

    /**
     * 左流精确相交网格枚举（严格固定 precision 长度，绝不降级缩短键长）。
     */
    public static Set<String> coverGeometryExpanded(Geometry geom, double distanceMeters, int precision) {
        Set<String> cells = new LinkedHashSet<>();
        if (geom == null || geom.isEmpty()) return cells;

        double[] step = cellStepSizes(precision);
        double lonStep = step[0];
        double latStep = step[1];
        double dMeters = Math.max(0.0, distanceMeters);

        // 不能降级到质心附近的少量网格，否则会丢失内部及边界候选。
        Envelope env = geom.getEnvelopeInternal();
        double dLat = dMeters / METERS_PER_DEG_LAT;
        double refLat = Math.max(Math.abs(env.getMinY()), Math.abs(env.getMaxY()));
        double cosLat = Math.max(Math.cos(Math.toRadians(Math.min(refLat, 89.0))), 0.02);
        double dLon = dMeters / (METERS_PER_DEG_LAT * cosLat);

        double minLon = clampLon(env.getMinX() - dLon);
        double maxLon = clampLon(env.getMaxX() + dLon);
        double minLat = clampLat(env.getMinY() - dLat);
        double maxLat = clampLat(env.getMaxY() + dLat);

        long xStart = (long) Math.floor((minLon + 180.0) / lonStep);
        long xEnd = (long) Math.floor((maxLon + 180.0) / lonStep);
        long yStart = (long) Math.floor((minLat + 90.0) / latStep);
        long yEnd = (long) Math.floor((maxLat + 90.0) / latStep);

        if ((double) (xEnd - xStart + 1) * (yEnd - yStart + 1) > 2_000_000)
            throw new IllegalArgumentException("单个几何包络超过 200 万个候选网格，请降低网格精度或拆分几何");
        PreparedGeometry prep = geom instanceof Point ? null : PreparedGeometryFactory.prepare(geom);
        for (long y = yStart; y <= yEnd; y++) {
            double cMinLat = -90.0 + y * latStep;
            double cMaxLat = cMinLat + latStep;
            double centerLat = clampLat(cMinLat + latStep * 0.5);
            for (long x = xStart; x <= xEnd; x++) {
                double cMinLon = -180.0 + x * lonStep;
                double cMaxLon = cMinLon + lonStep;
                if (prep != null) {
                    Geometry expandedCell = createBox(
                            clampLon(cMinLon - dLon), clampLat(cMinLat - dLat),
                            clampLon(cMaxLon + dLon), clampLat(cMaxLat + dLat));
                    if (!prep.intersects(expandedCell)) {
                        continue;
                    }
                }
                double centerLon = clampLon(cMinLon + lonStep * 0.5);
                cells.add(encode(centerLon, centerLat, precision));
            }
        }
        return cells;
    }

    private static Polygon createBox(double minLon, double minLat, double maxLon, double maxLat) {
        return GF.createPolygon(new Coordinate[]{
                new Coordinate(minLon, minLat),
                new Coordinate(maxLon, minLat),
                new Coordinate(maxLon, maxLat),
                new Coordinate(minLon, maxLat),
                new Coordinate(minLon, minLat)
        });
    }

    private static double clampLon(double lon) {
        if (lon < -180.0) return -180.0;
        if (lon >= 180.0) return 179.9999999;
        return lon;
    }

    private static double clampLat(double lat) {
        if (lat < -90.0) return -90.0;
        if (lat >= 90.0) return 89.9999999;
        return lat;
    }
}
