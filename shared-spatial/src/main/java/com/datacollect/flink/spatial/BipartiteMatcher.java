package com.datacollect.flink.spatial;

import com.datacollect.flink.GenericRow;

import java.io.Serializable;
import java.util.*;

/**
 * 连通分量二分图全局最优 1:1 消歧器（替代两轮串联 ROW_NUMBER 截断）。
 * - 边数 <= 50 的连通分量：执行精确最大权二分图匹配（Kuhn-Munkres / Hungarian）
 * - 边数 > 50 的连通分量：保留全部候选边，按 (score DESC, distance ASC, leftId ASC, rightId ASC) 全序贪心扫描
 */
public final class BipartiteMatcher {
    private static final int EXACT_EDGE_LIMIT = 50;

    private BipartiteMatcher() {}

    public static final class CandidateEdge implements Serializable {
        private static final long serialVersionUID = 1L;
        public final String leftId;
        public final String rightId;
        public final double score;
        public final double distanceMeters;
        public final String matchedName;
        public final GenericRow leftRow;
        public final GenericRow rightRow;

        public CandidateEdge(String leftId, String rightId, double score, double distanceMeters,
                             String matchedName, GenericRow leftRow, GenericRow rightRow) {
            this.leftId = leftId;
            this.rightId = rightId;
            this.score = score;
            this.distanceMeters = distanceMeters;
            this.matchedName = matchedName;
            this.leftRow = leftRow;
            this.rightRow = rightRow;
        }
    }

    public static final Comparator<CandidateEdge> EDGE_ORDER = (a, b) -> {
        int c = Double.compare(b.score, a.score);
        if (c != 0) return c;
        c = Double.compare(a.distanceMeters, b.distanceMeters);
        if (c != 0) return c;
        c = a.leftId.compareTo(b.leftId);
        if (c != 0) return c;
        return a.rightId.compareTo(b.rightId);
    };

    public static List<CandidateEdge> resolveOneToOne(Collection<CandidateEdge> rawEdges) {
        if (rawEdges == null || rawEdges.isEmpty()) return List.of();

        // 1. 按 (leftId, rightId) 去重，保留最高分边
        Map<String, CandidateEdge> dedup = new LinkedHashMap<>();
        for (CandidateEdge e : rawEdges) {
            String key = e.leftId + "\u0000" + e.rightId;
            CandidateEdge prev = dedup.get(key);
            if (prev == null || EDGE_ORDER.compare(e, prev) < 0) {
                dedup.put(key, e);
            }
        }

        // 2. 并查集切分不相交的二分图连通分量
        Map<String, String> parent = new HashMap<>();
        for (CandidateEdge e : dedup.values()) {
            String lKey = "L:" + e.leftId;
            String rKey = "R:" + e.rightId;
            parent.putIfAbsent(lKey, lKey);
            parent.putIfAbsent(rKey, rKey);
            union(parent, lKey, rKey);
        }

        Map<String, List<CandidateEdge>> components = new LinkedHashMap<>();
        for (CandidateEdge e : dedup.values()) {
            String root = find(parent, "L:" + e.leftId);
            components.computeIfAbsent(root, k -> new ArrayList<>()).add(e);
        }

        List<CandidateEdge> winners = new ArrayList<>();
        for (List<CandidateEdge> comp : components.values()) {
            if (comp.size() == 1) {
                winners.add(comp.get(0));
            } else if (comp.size() <= EXACT_EDGE_LIMIT) {
                winners.addAll(solveExactMaxWeight(comp));
            } else {
                winners.addAll(solveGlobalGreedy(comp));
            }
        }
        winners.sort(EDGE_ORDER);
        return winners;
    }

    private static List<CandidateEdge> solveGlobalGreedy(List<CandidateEdge> edges) {
        List<CandidateEdge> sorted = new ArrayList<>(edges);
        sorted.sort(EDGE_ORDER);
        Set<String> usedL = new HashSet<>();
        Set<String> usedR = new HashSet<>();
        List<CandidateEdge> out = new ArrayList<>();
        for (CandidateEdge e : sorted) {
            if (!usedL.contains(e.leftId) && !usedR.contains(e.rightId)) {
                usedL.add(e.leftId);
                usedR.add(e.rightId);
                out.add(e);
            }
        }
        return out;
    }

    /**
     * 精确最大权二分图匹配（Kuhn-Munkres / Hungarian 算法，求最小成本等价转化为最大权）。
     */
    private static List<CandidateEdge> solveExactMaxWeight(List<CandidateEdge> edges) {
        List<String> lefts = new ArrayList<>();
        List<String> rights = new ArrayList<>();
        Map<String, Integer> lIdx = new LinkedHashMap<>();
        Map<String, Integer> rIdx = new LinkedHashMap<>();
        for (CandidateEdge e : edges) {
            lIdx.computeIfAbsent(e.leftId, k -> { lefts.add(k); return lefts.size() - 1; });
            rIdx.computeIfAbsent(e.rightId, k -> { rights.add(k); return rights.size() - 1; });
        }
        int nL = lefts.size();
        int nR = rights.size();
        int n = Math.max(nL, nR);

        CandidateEdge[][] edgeMatrix = new CandidateEdge[nL][nR];
        double[][] weight = new double[n][n];
        double maxW = 0.0;
        for (CandidateEdge e : edges) {
            int i = lIdx.get(e.leftId);
            int j = rIdx.get(e.rightId);
            edgeMatrix[i][j] = e;
            // 正权重（加微小距离惩罚作为平分决胜）
            double w = Math.max(0.001, e.score + 1.0 - Math.min(e.distanceMeters, 1e6) * 1e-9);
            weight[i][j] = w;
            if (w > maxW) maxW = w;
        }

        // 转为最小化代价矩阵 cost[i][j] = maxW - weight[i][j] (1-indexed Hungarian)
        double[] u = new double[n + 1];
        double[] v = new double[n + 1];
        int[] p = new int[n + 1];
        int[] way = new int[n + 1];

        for (int i = 1; i <= n; i++) {
            p[0] = i;
            int j0 = 0;
            double[] minv = new double[n + 1];
            Arrays.fill(minv, Double.POSITIVE_INFINITY);
            boolean[] used = new boolean[n + 1];
            do {
                used[j0] = true;
                int i0 = p[j0];
                double delta = Double.POSITIVE_INFINITY;
                int j1 = 0;
                for (int j = 1; j <= n; j++) {
                    if (!used[j]) {
                        double cur = (maxW - weight[i0 - 1][j - 1]) - u[i0] - v[j];
                        if (cur < minv[j]) {
                            minv[j] = cur;
                            way[j] = j0;
                        }
                        if (minv[j] < delta) {
                            delta = minv[j];
                            j1 = j;
                        }
                    }
                }
                for (int j = 0; j <= n; j++) {
                    if (used[j]) {
                        u[p[j]] += delta;
                        v[j] -= delta;
                    } else {
                        minv[j] -= delta;
                    }
                }
                j0 = j1;
            } while (p[j0] != 0);
            do {
                int j1 = way[j0];
                p[j0] = p[j1];
                j0 = j1;
            } while (j0 != 0);
        }

        List<CandidateEdge> matched = new ArrayList<>();
        for (int j = 1; j <= n; j++) {
            int i = p[j];
            if (i >= 1 && i <= nL && j <= nR) {
                CandidateEdge e = edgeMatrix[i - 1][j - 1];
                if (e != null) {
                    matched.add(e);
                }
            }
        }
        return matched;
    }

    private static String find(Map<String, String> parent, String x) {
        String r = x;
        while (!r.equals(parent.get(r))) {
            r = parent.get(r);
        }
        String cur = x;
        while (!cur.equals(r)) {
            String next = parent.get(cur);
            parent.put(cur, r);
            cur = next;
        }
        return r;
    }

    private static void union(Map<String, String> parent, String a, String b) {
        String ra = find(parent, a);
        String rb = find(parent, b);
        if (!ra.equals(rb)) {
            parent.put(ra, rb);
        }
    }
}
