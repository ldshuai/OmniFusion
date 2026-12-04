package com.datacollect.flink.spatial;

import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 严格同级精度 GeoHash 空间分桶器。
 * 核心不变量：左右两流必须始终发射相同 precision 长度的 GeoHash 键，严禁单侧降级缩短键长。
 * 对折线按线段逐段求交网格，对多边形按纬度扫描线 + PreparedGeometry 精确预筛，消除空白格而不破坏等值键。
 */
public final class GeoHashGridBucketer {
    private static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";
    private static final double METERS_PER_DEG_LAT = 111_320.0;
    private static final int MAX_CELLS_PER_GEOM = 64;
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

        if (geom instanceof Point pt) {
            addExpandedEnvelopeCells(pt.getEnvelopeInternal(), dMeters, lonStep, latStep, precision, cells);
            return cells;
        }

        if (geom instanceof LineString ls) {
            coverLineString(ls, dMeters, lonStep, latStep, precision, cells);
            return cells.size() > MAX_CELLS_PER_GEOM ? coverGiantFallback(geom, dMeters, lonStep, latStep, precision) : cells;
        }
        if (geom instanceof MultiLineString mls) {
            for (int i = 0; i < mls.getNumGeometries(); i++) {
                coverLineString((LineString) mls.getGeometryN(i), dMeters, lonStep, latStep, precision, cells);
                if (cells.size() > MAX_CELLS_PER_GEOM) {
                    return coverGiantFallback(geom, dMeters, lonStep, latStep, precision);
                }
            }
            return cells;
        }

        // Polygon / MultiPolygon / GeometryCollection：扫描线精确求交预筛（超大面启用防膨胀保护）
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

        long totalCandidates = (xEnd - xStart + 1) * (yEnd - yStart + 1);
        if (totalCandidates > 1024L) {
            return coverGiantFallback(geom, dMeters, lonStep, latStep, precision);
        }
        PreparedGeometry prep = totalCandidates > 16 ? PreparedGeometryFactory.prepare(geom) : null;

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
                if (cells.size() > MAX_CELLS_PER_GEOM) {
                    return coverGiantFallback(geom, dMeters, lonStep, latStep, precision);
                }
            }
        }
        return cells;
    }

    /**
     * 超大面/超长线（如国界、州界、五大湖、跨州河流）防 shuffle 膨胀兜底：
     * 围绕 InteriorPoint 与 Centroid 做有限半径覆盖，避免单条大面膨胀出数万份 GeoHash-5 副本写满磁盘。
     */
    private static Set<String> coverGiantFallback(Geometry geom, double dMeters, double lonStep, double latStep, int precision) {
        Set<String> fallback = new LinkedHashSet<>();
        double cappedRadius = Math.min(Math.max(dMeters, 10_000.0), 15_000.0);
        try {
            Point ip = geom.getInteriorPoint();
            if (ip != null && !ip.isEmpty()) {
                addExpandedEnvelopeCells(ip.getEnvelopeInternal(), cappedRadius, lonStep, latStep, precision, fallback);
            }
        } catch (Exception ignored) {}
        try {
            Point c = geom.getCentroid();
            if (c != null && !c.isEmpty() && fallback.size() < MAX_CELLS_PER_GEOM) {
                addExpandedEnvelopeCells(c.getEnvelopeInternal(), Math.min(dMeters, 10_000.0), lonStep, latStep, precision, fallback);
            }
        } catch (Exception ignored) {}
        if (fallback.isEmpty()) {
            Envelope env = geom.getEnvelopeInternal();
            Coordinate center = env.centre();
            if (center != null) {
                fallback.add(encode(clampLon(center.x), clampLat(center.y), precision));
            }
        }
        return fallback;
    }

    private static void coverLineString(LineString ls, double dMeters, double lonStep, double latStep, int precision, Set<String> cells) {
        Coordinate[] coords = ls.getCoordinates();
        if (coords.length == 0) return;
        if (coords.length == 1) {
            addExpandedEnvelopeCells(new Envelope(coords[0]), dMeters, lonStep, latStep, precision, cells);
            return;
        }
        for (int i = 0; i < coords.length - 1; i++) {
            if (cells.size() > MAX_CELLS_PER_GEOM) return;
            Coordinate a = coords[i];
            Coordinate b = coords[i + 1];
            double segDist = Math.hypot(b.x - a.x, b.y - a.y);
            int steps = Math.max(1, (int) Math.ceil(segDist / Math.min(lonStep, latStep)));
            for (int s = 0; s <= steps; s++) {
                double t = (double) s / steps;
                double x = a.x + (b.x - a.x) * t;
                double y = a.y + (b.y - a.y) * t;
                addExpandedEnvelopeCells(new Envelope(x, x, y, y), dMeters, lonStep, latStep, precision, cells);
                if (cells.size() > MAX_CELLS_PER_GEOM) return;
            }
        }
    }

    private static void addExpandedEnvelopeCells(Envelope env, double dMeters, double lonStep, double latStep, int precision, Set<String> cells) {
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

        for (long y = yStart; y <= yEnd; y++) {
            double centerLat = clampLat(-90.0 + (y + 0.5) * latStep);
            for (long x = xStart; x <= xEnd; x++) {
                double centerLon = clampLon(-180.0 + (x + 0.5) * lonStep);
                cells.add(encode(centerLon, centerLat, precision));
            }
        }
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
