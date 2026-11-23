from __future__ import annotations

from collections import defaultdict, deque
from typing import Any, Dict, List, Set, Tuple


def _build_adj(nodes: List[Dict[str, Any]], edges: List[Dict[str, Any]]) -> Tuple[List[str], Dict[str, Set[str]]]:
    node_ids = [str(n["id"]) for n in nodes]
    node_set = set(node_ids)
    adj: Dict[str, Set[str]] = {nid: set() for nid in node_ids}
    for e in edges:
        s = str(e.get("source"))
        t = str(e.get("target"))
        if s in node_set and t in node_set and s != t:
            adj[s].add(t)
            adj[t].add(s)
    return node_ids, adj


def _connected_components(node_ids: List[str], adj: Dict[str, Set[str]]) -> Dict[str, Any]:
    visited: Set[str] = set()
    groups: List[Dict[str, Any]] = []
    node_group: Dict[str, int] = {}
    cid = 0
    for nid in node_ids:
        if nid in visited:
            continue
        cid += 1
        comp: List[str] = []
        q = deque([nid])
        visited.add(nid)
        while q:
            cur = q.popleft()
            comp.append(cur)
            node_group[cur] = cid
            for nb in adj[cur]:
                if nb not in visited:
                    visited.add(nb)
                    q.append(nb)
        groups.append({"groupId": cid, "size": len(comp), "nodeIds": comp})
    groups.sort(key=lambda g: g["size"], reverse=True)
    return {
        "algorithm": "connected_components",
        "summary": f"共发现 {len(groups)} 个连通分量，最大分量含 {groups[0]['size'] if groups else 0} 个节点",
        "groups": groups,
        "nodeScores": {nid: float(node_group[nid]) for nid in node_ids},
        "nodeGroups": node_group,
    }


def _community_detection(node_ids: List[str], adj: Dict[str, Set[str]]) -> Dict[str, Any]:
    """Label Propagation 社区发现算法"""
    labels: Dict[str, str] = {nid: nid for nid in node_ids}
    for _ in range(25):
        changed = False
        for nid in node_ids:
            nbs = adj[nid]
            if not nbs:
                continue
            freq: Dict[str, int] = defaultdict(int)
            for nb in nbs:
                freq[labels[nb]] += 1
            best_label = sorted(freq.items(), key=lambda x: (-x[1], x[0]))[0][0]
            if labels[nid] != best_label:
                labels[nid] = best_label
                changed = True
        if not changed:
            break

    bucket: Dict[str, List[str]] = defaultdict(list)
    for nid, lbl in labels.items():
        bucket[lbl].append(nid)

    groups = []
    node_group: Dict[str, int] = {}
    for idx, (_, members) in enumerate(sorted(bucket.items(), key=lambda x: -len(x[1])), start=1):
        groups.append({"groupId": idx, "size": len(members), "nodeIds": members})
        for m in members:
            node_group[m] = idx

    return {
        "algorithm": "community_detection",
        "summary": f"社区发现共划分 {len(groups)} 个业务社区",
        "groups": groups,
        "nodeScores": {nid: float(len(adj[nid])) for nid in node_ids},
        "nodeGroups": node_group,
    }


def _degree_centrality(node_ids: List[str], adj: Dict[str, Set[str]]) -> Dict[str, Any]:
    n = len(node_ids)
    denom = max(1, n - 1)
    scores = {nid: round(len(adj[nid]) / denom, 4) for nid in node_ids}
    ranked = sorted(scores.items(), key=lambda x: -x[1])
    return {
        "algorithm": "degree_centrality",
        "summary": f"度中心度计算完成，最高节点 {ranked[0][0]} ({ranked[0][1]})" if ranked else "空图",
        "nodeScores": scores,
        "ranking": [{"nodeId": k, "score": v, "degree": len(adj[k])} for k, v in ranked],
    }


def _betweenness_centrality(node_ids: List[str], adj: Dict[str, Set[str]]) -> Dict[str, Any]:
    """Brandes 标准中介中心度算法"""
    cb: Dict[str, float] = {nid: 0.0 for nid in node_ids}
    for s in node_ids:
        stack: List[str] = []
        pred: Dict[str, List[str]] = {w: [] for w in node_ids}
        sigma: Dict[str, float] = {w: 0.0 for w in node_ids}
        sigma[s] = 1.0
        dist: Dict[str, int] = {w: -1 for w in node_ids}
        dist[s] = 0
        q = deque([s])
        while q:
            v = q.popleft()
            stack.append(v)
            for w in adj[v]:
                if dist[w] < 0:
                    q.append(w)
                    dist[w] = dist[v] + 1
                if dist[w] == dist[v] + 1:
                    sigma[w] += sigma[v]
                    pred[w].append(v)
        delta: Dict[str, float] = {w: 0.0 for w in node_ids}
        while stack:
            w = stack.pop()
            for v in pred[w]:
                if sigma[w] > 0:
                    delta[v] += (sigma[v] / sigma[w]) * (1.0 + delta[w])
            if w != s:
                cb[w] += delta[w]

    n = len(node_ids)
    scale = 1.0 / ((n - 1) * (n - 2)) if n > 2 else 1.0
    scores = {nid: round(cb[nid] * scale, 4) for nid in node_ids}
    ranked = sorted(scores.items(), key=lambda x: -x[1])
    return {
        "algorithm": "betweenness_centrality",
        "summary": f"中介中心度计算完成，关键枢纽节点 {ranked[0][0]} ({ranked[0][1]})" if ranked else "空图",
        "nodeScores": scores,
        "ranking": [{"nodeId": k, "score": v} for k, v in ranked],
    }


def _closeness_centrality(node_ids: List[str], adj: Dict[str, Set[str]]) -> Dict[str, Any]:
    n = len(node_ids)
    scores: Dict[str, float] = {}
    for s in node_ids:
        dist = {s: 0}
        q = deque([s])
        while q:
            v = q.popleft()
            for w in adj[v]:
                if w not in dist:
                    dist[w] = dist[v] + 1
                    q.append(w)
        total_dist = sum(dist.values())
        reachable = len(dist) - 1
        if total_dist > 0 and n > 1:
            # Wasserman-Faust 归一化接近中心度（适配非连通图）
            scores[s] = round((reachable / total_dist) * (reachable / (n - 1)), 4)
        else:
            scores[s] = 0.0
    ranked = sorted(scores.items(), key=lambda x: -x[1])
    return {
        "algorithm": "closeness_centrality",
        "summary": f"接近中心度计算完成，核心节点 {ranked[0][0]} ({ranked[0][1]})" if ranked else "空图",
        "nodeScores": scores,
        "ranking": [{"nodeId": k, "score": v} for k, v in ranked],
    }


def run_graph_algorithm(algorithm: str, nodes: List[Dict[str, Any]], edges: List[Dict[str, Any]]) -> Dict[str, Any]:
    node_ids, adj = _build_adj(nodes, edges)
    algo = (algorithm or "degree_centrality").lower()
    if algo == "connected_components":
        return _connected_components(node_ids, adj)
    if algo == "community_detection":
        return _community_detection(node_ids, adj)
    if algo == "degree_centrality":
        return _degree_centrality(node_ids, adj)
    if algo == "betweenness_centrality":
        return _betweenness_centrality(node_ids, adj)
    if algo == "closeness_centrality":
        return _closeness_centrality(node_ids, adj)
    raise ValueError(f"不支持的图算法模型: {algorithm}")
