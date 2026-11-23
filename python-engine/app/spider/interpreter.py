import asyncio
import json
import os
import re
import time
from io import BytesIO
from typing import Any, Dict, List, Optional, Set
from urllib.parse import urlparse

import httpx
from jsonpath_ng import parse as jsonpath_parse
from minio import Minio
from parsel import Selector


TEMPLATE_RE = re.compile(r"\{\{\s*([^}]+?)\s*\}\}")


def render_template(value: Any, ctx: Dict[str, Any]) -> Any:
    if isinstance(value, str):
        def repl(m):
            expr = m.group(1).strip()
            val = eval_expr(expr, ctx)
            return "" if val is None else str(val)
        return TEMPLATE_RE.sub(repl, value)
    if isinstance(value, dict):
        return {k: render_template(v, ctx) for k, v in value.items()}
    if isinstance(value, list):
        return [render_template(v, ctx) for v in value]
    return value


def eval_expr(expr: str, ctx: Dict[str, Any]) -> Any:
    if not expr:
        return True
    cleaned = expr.strip()
    if cleaned.startswith("{{") and cleaned.endswith("}}"):
        cleaned = cleaned[2:-2].strip()
    safe_builtins = {
        "len": len, "int": int, "float": float, "str": str, "bool": bool,
        "min": min, "max": max, "abs": abs, "sum": sum, "list": list,
    }
    try:
        return eval(cleaned, {"__builtins__": safe_builtins}, ctx)
    except Exception:
        # 尝试按点路径取值
        cur: Any = ctx
        for part in cleaned.split("."):
            if isinstance(cur, dict) and part in cur:
                cur = cur[part]
            else:
                return None
        return cur


def extract_values(content: str, mode: str, expr: str, multiple: bool) -> Any:
    m = (mode or "CSS").upper()
    if m == "CSS":
        sel = Selector(text=content)
        res = sel.css(expr).getall()
        return res if multiple else (res[0] if res else None)
    if m == "XPATH":
        sel = Selector(text=content)
        res = sel.xpath(expr).getall()
        return res if multiple else (res[0] if res else None)
    if m == "REGEX":
        res = re.findall(expr, content, flags=re.S)
        return res if multiple else (res[0] if res else None)
    if m == "JSONPATH":
        data = json.loads(content)
        matches = [match.value for match in jsonpath_parse(expr).find(data)]
        return matches if multiple else (matches[0] if matches else None)
    raise ValueError(f"Unsupported extractor mode: {mode}")


class SpiderInterpreter:
    def __init__(self, core_url: str, internal_token: str, minio_endpoint: str, minio_ak: str, minio_sk: str):
        self.core_url = core_url.rstrip("/")
        self.internal_token = internal_token
        self.minio_endpoint = minio_endpoint
        self.minio_ak = minio_ak
        self.minio_sk = minio_sk
        self.seen_urls: Set[str] = set()
        self.node_logs: List[Dict[str, Any]] = []
        self.extracted_outputs: List[Dict[str, Any]] = []
        self.max_steps = 500
        self.step_count = 0

    def _get_minio(self) -> Minio:
        parsed = urlparse(self.minio_endpoint)
        host = parsed.netloc or parsed.path
        secure = parsed.scheme == "https"
        return Minio(host, access_key=self.minio_ak, secret_key=self.minio_sk, secure=secure)

    async def run(self, flow_json: Dict[str, Any], dry_run: bool = False, depth: int = 0) -> Dict[str, Any]:
        if depth > 5:
            raise RuntimeError("子流程嵌套层级超过最大限制 (5)")
        t0 = time.time()
        nodes = {n["id"]: n for n in flow_json.get("nodes", [])}
        edges = flow_json.get("edges", [])
        out_edges: Dict[str, List[Dict[str, Any]]] = {}
        for e in edges:
            out_edges.setdefault(e["source"], []).append(e)

        start_node = next((n for n in nodes.values() if n.get("type", "").upper() == "START"), None)
        if not start_node and nodes:
            start_node = next(iter(nodes.values()))
        if not start_node:
            return {"success": False, "error": "爬虫流程为空", "logs": [], "outputs": []}

        ctx: Dict[str, Any] = {}
        try:
            await self._exec_chain(start_node["id"], nodes, out_edges, ctx, dry_run, depth)
            return {
                "success": True,
                "durationMs": int((time.time() - t0) * 1000),
                "logs": self.node_logs,
                "outputs": self.extracted_outputs[:200],
                "variables": {k: v for k, v in ctx.items() if k != "last_response"},
            }
        except Exception as ex:
            return {
                "success": False,
                "error": str(ex),
                "durationMs": int((time.time() - t0) * 1000),
                "logs": self.node_logs,
                "outputs": self.extracted_outputs[:200],
            }

    async def _exec_chain(
        self,
        node_id: str,
        nodes: Dict[str, Dict[str, Any]],
        out_edges: Dict[str, List[Dict[str, Any]]],
        ctx: Dict[str, Any],
        dry_run: bool,
        depth: int,
    ) -> None:
        cur_id: Optional[str] = node_id
        while cur_id:
            self.step_count += 1
            if self.step_count > self.max_steps:
                raise RuntimeError(f"流程执行步数超过上限 ({self.max_steps})，请检查循环终止条件")
            node = nodes.get(cur_id)
            if not node:
                break

            ntype = node.get("type", "").upper()
            label = node.get("label") or cur_id
            params = node.get("params") or {}
            nt0 = time.time()

            if ntype == "LOOP":
                await self._exec_loop(node, nodes, out_edges, ctx, dry_run, depth)
                done_edges = [e for e in out_edges.get(cur_id, []) if (e.get("branch") or "").upper() == "DONE"]
                cur_id = self._pick_next(done_edges, ctx)
                continue

            log_msg = ""
            out_cnt = 0
            try:
                if ntype == "START":
                    log_msg = "流程开始"
                elif ntype == "END":
                    log_msg = "流程等待结束"
                elif ntype == "VARIABLE":
                    raw_vars = params.get("vars") or {}
                    if isinstance(raw_vars, str):
                        raw_vars = json.loads(raw_vars) if raw_vars.strip() else {}
                    for k, v in raw_vars.items():
                        ctx[k] = render_template(v, ctx)
                    log_msg = f"设置变量: {list(raw_vars.keys())}"
                elif ntype == "CRAWL":
                    out_cnt, log_msg = await self._exec_crawl(params, ctx)
                elif ntype == "SQL":
                    out_cnt, log_msg = await self._exec_sql(params, ctx, dry_run)
                elif ntype == "OSS_OUTPUT":
                    out_cnt, log_msg = self._exec_oss(params, ctx, dry_run)
                elif ntype == "SUB_FLOW":
                    out_cnt, log_msg = await self._exec_subflow(params, ctx, dry_run, depth)
                elif ntype == "OUTPUT":
                    fields = params.get("fields") or ""
                    keys = [k.strip() for k in fields.split(",") if k.strip()] if isinstance(fields, str) else list(fields)
                    rec = {k: ctx.get(k) for k in keys} if keys else {k: v for k, v in ctx.items() if k != "last_response"}
                    self.extracted_outputs.append(rec)
                    out_cnt = 1
                    log_msg = f"输出结果记录: {list(rec.keys())}"
                else:
                    log_msg = f"跳过未知节点类型: {ntype}"

                self.node_logs.append({
                    "nodeId": cur_id, "nodeName": label, "operatorKey": ntype,
                    "status": "SUCCESS", "inRows": 0, "outRows": out_cnt,
                    "durationMs": int((time.time() - nt0) * 1000), "log": log_msg, "error": None,
                })
            except Exception as ex:
                self.node_logs.append({
                    "nodeId": cur_id, "nodeName": label, "operatorKey": ntype,
                    "status": "FAILED", "inRows": 0, "outRows": 0,
                    "durationMs": int((time.time() - nt0) * 1000), "log": f"节点失败: {ex}", "error": str(ex),
                })
                raise

            if ntype == "END":
                break
            cur_id = self._pick_next(out_edges.get(cur_id, []), ctx)

    async def _exec_loop(
        self,
        node: Dict[str, Any],
        nodes: Dict[str, Dict[str, Any]],
        out_edges: Dict[str, List[Dict[str, Any]]],
        ctx: Dict[str, Any],
        dry_run: bool,
        depth: int,
    ) -> None:
        params = node.get("params") or {}
        mode = (params.get("mode") or "RANGE").upper()
        var_name = params.get("varName") or "i"
        body_edges = [e for e in out_edges.get(node["id"], []) if (e.get("branch") or "BODY").upper() == "BODY"]
        if not body_edges:
            return
        body_start = body_edges[0]["target"]

        if mode == "LIST":
            source_var = params.get("listVar") or "items"
            iterable = ctx.get(source_var) or []
            if not isinstance(iterable, list):
                iterable = [iterable]
        else:
            start = int(params.get("start", 1))
            end = int(params.get("end", 2))
            iterable = list(range(start, end + 1))

        self.node_logs.append({
            "nodeId": node["id"], "nodeName": node.get("label") or "循环", "operatorKey": "LOOP",
            "status": "SUCCESS", "inRows": 0, "outRows": len(iterable),
            "durationMs": 0, "log": f"开始循环 ({mode}), 迭代次数: {len(iterable)}", "error": None,
        })
        for val in iterable:
            ctx[var_name] = val
            await self._exec_chain(body_start, nodes, out_edges, ctx, dry_run, depth)

    async def _exec_crawl(self, params: Dict[str, Any], ctx: Dict[str, Any]) -> tuple[int, str]:
        method = (params.get("method") or "GET").upper()
        url = render_template(params.get("url") or "", ctx)
        if not url:
            raise ValueError("爬取 URL 不能为空")
        if params.get("dedupUrl", True) and url in self.seen_urls:
            return 0, f"URL 已去重跳过: {url}"
        self.seen_urls.add(url)

        delay_ms = int(params.get("delayMs") or 0)
        if delay_ms > 0:
            await asyncio.sleep(min(delay_ms, 5000) / 1000.0)

        headers = params.get("headers") or {}
        if isinstance(headers, str):
            headers = json.loads(headers) if headers.strip() else {}
        headers = render_template(headers, ctx)

        cookies = params.get("cookies") or {}
        if isinstance(cookies, str):
            cookies = json.loads(cookies) if cookies.strip() else {}
        cookies = render_template(cookies, ctx)

        query_params = params.get("queryParams") or {}
        if isinstance(query_params, str):
            query_params = json.loads(query_params) if query_params.strip() else {}
        query_params = render_template(query_params, ctx)

        body_type = (params.get("bodyType") or "NONE").upper()
        body_raw = render_template(params.get("body") or "", ctx)
        proxy = (params.get("proxy") or "").strip() or None
        timeout_sec = float(params.get("timeoutSec") or 15)
        retries = max(0, int(params.get("retries") or 0))
        verify_tls = bool(params.get("verifyTls", True))

        req_kwargs: Dict[str, Any] = {"headers": headers, "cookies": cookies, "params": query_params}
        if body_type == "RAW" and body_raw:
            req_kwargs["content"] = body_raw.encode("utf-8")
        elif body_type == "FORM_DATA" and body_raw:
            req_kwargs["data"] = json.loads(body_raw) if isinstance(body_raw, str) else body_raw

        last_err = None
        resp = None
        async with httpx.AsyncClient(verify=verify_tls, proxy=proxy, timeout=timeout_sec, follow_redirects=True) as client:
            for attempt in range(retries + 1):
                try:
                    resp = await client.request(method, url, **req_kwargs)
                    break
                except Exception as ex:
                    last_err = ex
                    if attempt < retries:
                        await asyncio.sleep(0.3 * (attempt + 1))
        if resp is None:
            raise RuntimeError(f"HTTP 请求失败 ({url}): {last_err}")

        ctx["status_code"] = resp.status_code
        ctx["last_response"] = resp.text

        extractors = params.get("extractors") or []
        if isinstance(extractors, str):
            extractors = json.loads(extractors) if extractors.strip() else []

        extracted_map: Dict[str, Any] = {}
        count = 0
        for ext in extractors:
            name = ext.get("name")
            if not name:
                continue
            val = extract_values(resp.text, ext.get("mode", "CSS"), ext.get("expr", ""), bool(ext.get("multiple", True)))
            ctx[name] = val
            extracted_map[name] = val
            count = max(count, len(val) if isinstance(val, list) else (1 if val is not None else 0))

        # 组装结构化预览输出
        if extracted_map:
            list_keys = [k for k, v in extracted_map.items() if isinstance(v, list)]
            if list_keys:
                max_len = max(len(extracted_map[k]) for k in list_keys)
                for i in range(max_len):
                    row = {}
                    for k, v in extracted_map.items():
                        row[k] = (v[i] if i < len(v) else None) if isinstance(v, list) else v
                    self.extracted_outputs.append(row)
            else:
                self.extracted_outputs.append(extracted_map)

        return count, f"{method} {url} -> HTTP {resp.status_code}, 提取 {count} 条"

    async def _exec_sql(self, params: Dict[str, Any], ctx: Dict[str, Any], dry_run: bool) -> tuple[int, str]:
        ds_id = params.get("datasourceId")
        sql_tpl = params.get("sql") or ""
        iterate_var = (params.get("iterateVar") or "").strip()
        if not ds_id or not sql_tpl:
            raise ValueError("SQL 节点必须配置数据源 ID 与 SQL 语句")
        if dry_run:
            return 0, f"[调试模式] 跳过真实执行 SQL (数据源 #{ds_id})"

        sqls: List[str] = []
        if iterate_var and isinstance(ctx.get(iterate_var), list):
            for idx, item in enumerate(ctx[iterate_var]):
                sub_ctx = {**ctx, "item": item, "idx": idx}
                sqls.append(render_template(sql_tpl, sub_ctx))
        else:
            sqls.append(render_template(sql_tpl, ctx))

        affected = 0
        async with httpx.AsyncClient(timeout=20) as client:
            for sql in sqls:
                r = await client.post(
                    f"{self.core_url}/internal/datasource/{ds_id}/execute",
                    headers={"X-Internal-Token": self.internal_token},
                    json={"sql": sql},
                )
                if r.status_code >= 300:
                    raise RuntimeError(f"回调 Java 数据源执行 SQL 失败: {r.text}")
                body = r.json()
                if body.get("code", 0) != 0:
                    raise RuntimeError(body.get("message", "SQL 执行失败"))
                data = body.get("data") or {}
                affected += int(data.get("affectedRows") or data.get("count") or 1)
        return affected, f"在数据源 #{ds_id} 执行 {len(sqls)} 条 SQL，影响/返回 {affected} 行"

    def _exec_oss(self, params: Dict[str, Any], ctx: Dict[str, Any], dry_run: bool) -> tuple[int, str]:
        action = (params.get("action") or "UPLOAD").upper()
        bucket = params.get("bucket") or "datacollect-files"
        object_key = render_template(params.get("objectKey") or "spider/output.json", ctx)
        if dry_run:
            return 0, f"[调试模式] 跳过 OSS {action}: {bucket}/{object_key}"

        client = self._get_minio()
        if not client.bucket_exists(bucket):
            client.make_bucket(bucket)
        if action == "DELETE":
            client.remove_object(bucket, object_key)
            return 1, f"已从 OSS 删除: {bucket}/{object_key}"
        content = render_template(params.get("content") or "{{last_response}}", ctx)
        raw = content.encode("utf-8") if isinstance(content, str) else json.dumps(content, ensure_ascii=False).encode("utf-8")
        client.put_object(bucket, object_key, BytesIO(raw), length=len(raw), content_type="application/octet-stream")
        return 1, f"已上传至 OSS: {bucket}/{object_key} ({len(raw)} bytes)"

    async def _exec_subflow(self, params: Dict[str, Any], ctx: Dict[str, Any], dry_run: bool, depth: int) -> tuple[int, str]:
        sub_id = params.get("subFlowId")
        if not sub_id:
            raise ValueError("子流程节点未配置 subFlowId")
        async with httpx.AsyncClient(timeout=15) as client:
            r = await client.get(
                f"{self.core_url}/internal/spider/flow/{sub_id}",
                headers={"X-Internal-Token": self.internal_token},
            )
            if r.status_code >= 300:
                raise RuntimeError(f"拉取子流程 #{sub_id} 失败: {r.text}")
            sub_flow = (r.json().get("data") or {}).get("flow")
        res = await self.run(sub_flow, dry_run=dry_run, depth=depth + 1)
        if not res.get("success"):
            raise RuntimeError(f"子流程 #{sub_id} 执行失败: {res.get('error')}")
        return len(res.get("outputs", [])), f"子流程 #{sub_id} 执行完成"

    def _pick_next(self, edges: List[Dict[str, Any]], ctx: Dict[str, Any]) -> Optional[str]:
        for e in edges:
            cond = (e.get("condition") or "").strip()
            if not cond or bool(eval_expr(cond, ctx)):
                return e["target"]
        return None
