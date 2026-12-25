import asyncio
import json
import os
import re
import time
from io import BytesIO
from typing import Any, Dict, List, Optional, Set
from urllib.parse import urlparse, urljoin

import httpx
from jsonpath_ng import parse as jsonpath_parse
from minio import Minio
from parsel import Selector


TEMPLATE_RE = re.compile(r"\{\{\s*([^}]+?)\s*\}\}")
DEFAULT_USER_AGENT = "DataCollectSpider/1.0"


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


def _table_grid(content, selector, base_url):
    """Expand spans once per response. Empty cells must not shift subsequent rows."""
    tables = Selector(text=content).css(selector)
    if not tables:
        raise ValueError(f"未找到表格: {selector}")
    table = tables[0].root
    if table.tag != "table":
        raise ValueError("TABLE 选择器必须指向 table 元素（不含 tr、td）。可先用 table | headers 查看列号")
    for hidden in table.xpath('.//style|.//script|.//sup|.//*[contains(concat(" ", normalize-space(@class), " "), " sr-only ")]'):
        hidden.drop_tree()
    for br in table.xpath('.//br'):
        br.tail = ' ; ' + (br.tail or '')
    rows, headers, spans = [], [], {}
    for tr in table.xpath('./tr|./tbody/tr|./thead/tr'):
        cells = tr.xpath('./th|./td')
        is_header = not rows and not tr.xpath('./td')
        number = len(rows) + len(headers)
        row = {col: value for col, (until, value) in spans.items() if until > number}
        col = 1
        for cell in cells:
            while col in row:
                col += 1
            link = cell.xpath('(.//a[@href])[1]')
            value = {'text': ' '.join(cell.text_content().split()),
                     'href': urljoin(base_url, link[0].get('href')) if link else None,
                     'label': ' '.join(link[0].text_content().split()) if link else None}
            width, height = int(cell.get('colspan', 1)), int(cell.get('rowspan', 1))
            if not (1 <= width <= 512 and 1 <= height <= 65534 and col + width <= 513):
                raise ValueError("无效的表格跨度")
            for _ in range(width):
                row[col] = value
                if height > 1:
                    spans[col] = (number + height, value)
                col += 1
        if row:
            (headers if is_header else rows).append(row)
    if not rows:
        raise ValueError("表格没有数据行")
    layout = []
    for index in range(1, max(map(max, rows)) + 1):
        titles = [head[index]['text'].replace('\u00ad', '') for head in headers if index in head]
        title = ' / '.join(dict.fromkeys(titles))[:100]
        example = rows[0].get(index, {}).get('text', '')[:60]
        layout.append(f"{index}. {title} ({example})")
    return rows, layout


def extract_values(content: str, mode: str, expr: str, multiple: bool, *, tables=None, base_url="") -> Any:
    m = (mode or "CSS").upper()
    if m == "TABLE":
        match = re.fullmatch(r"(.+?)\s*\|\s*(headers|[1-9]\d*)(?:\s*\|\s*(text|href|label))?", expr.strip())
        if not match:
            raise ValueError("TABLE 格式: CSS表格选择器 | 列号(从1开始) | text、href 或 label")
        selector, index, field = match.groups()
        if tables is None:
            tables = {}
        if selector not in tables:
            tables[selector] = _table_grid(content, selector, base_url)
        rows, layout = tables[selector]
        if index == "headers":
            return layout if multiple else " | ".join(layout)
        if not any(int(index) in row for row in rows):
            raise ValueError(f"表格列不存在: {index}。实际列: " + " | ".join(layout[:20]))
        values = [row.get(int(index), {}).get(field or "text") for row in rows]
        return values if multiple else values[0]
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


class FlowContext(dict):
    # 字节只属于本次流程，不进入变量、日志和 JSON 输出。
    response_bytes: Optional[bytes] = None


class SpiderInterpreter:
    def __init__(self, core_url: str, internal_token: str, minio_endpoint: str, minio_ak: str, minio_sk: str):
        self.core_url = core_url.rstrip("/")
        self.internal_token = internal_token
        self.minio_endpoint = minio_endpoint
        self.minio_ak = minio_ak
        self.minio_sk = minio_sk
        self.seen_urls: Set[str] = set()
        self.cookie_jar: Dict[str, str] = {}
        self.node_logs: List[Dict[str, Any]] = []
        self.extracted_outputs: List[Dict[str, Any]] = []
        self.max_steps = 500
        self.step_count = 0

    def _parse_kv_pairs(self, raw: Any, ctx: Dict[str, Any], cookie_str_mode: bool = False) -> Dict[str, str]:
        """兼容 dict、KV 列表 [{key,value,enabled}]、JSON 字符串及分号 Cookie 字符串，并渲染 {{变量}}。"""
        if not raw:
            return {}
        parsed = raw
        if isinstance(raw, str):
            text = raw.strip()
            if not text:
                return {}
            try:
                parsed = json.loads(text)
            except Exception:
                if cookie_str_mode:
                    result: Dict[str, str] = {}
                    for part in text.split(";"):
                        if "=" in part:
                            k, v = part.split("=", 1)
                            kk = render_template(k.strip(), ctx)
                            if kk:
                                result[kk] = render_template(v.strip(), ctx)
                    return result
                return {}

        out: Dict[str, str] = {}
        if isinstance(parsed, dict):
            for k, v in parsed.items():
                kk = str(render_template(str(k), ctx)).strip()
                if kk:
                    vv = "" if v is None else str(render_template(v, ctx))
                    out[kk] = vv
        elif isinstance(parsed, list):
            for item in parsed:
                if not isinstance(item, dict):
                    continue
                if item.get("enabled", True) is False:
                    continue
                kk = str(render_template(str(item.get("key") or ""), ctx)).strip()
                if not kk:
                    continue
                raw_v = item.get("value")
                vv = "" if raw_v is None else str(render_template(raw_v, ctx))
                out[kk] = vv
        return out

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

        ctx = FlowContext()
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
        ctx: FlowContext,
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
        ctx: FlowContext,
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

    async def _exec_crawl(self, params: Dict[str, Any], ctx: FlowContext) -> tuple[int, str]:
        ctx.response_bytes = None
        method = (params.get("method") or "GET").upper()
        url = render_template(params.get("url") or "", ctx)
        if not url:
            raise ValueError("爬取 URL 不能为空")

        headers = self._parse_kv_pairs(params.get("headers"), ctx)
        existing_user_agent = next((v for k, v in headers.items() if k.lower() == "user-agent"), "")
        user_agent = render_template(params.get("userAgent") or "", ctx).strip()
        user_agent = user_agent or existing_user_agent or DEFAULT_USER_AGENT
        headers = {k: v for k, v in headers.items() if k.lower() != "user-agent"}
        headers["User-Agent"] = user_agent

        node_cookies = self._parse_kv_pairs(params.get("cookies"), ctx, cookie_str_mode=True)
        persist_cookies = bool(params.get("persistCookies", True))
        cookies: Dict[str, str] = {}
        if persist_cookies:
            cookies.update(self.cookie_jar)
        cookies.update(node_cookies)

        query_params = self._parse_kv_pairs(params.get("queryParams"), ctx)

        body_type = (params.get("bodyType") or "NONE").upper()
        body_raw_val = params.get("body")
        body_raw = render_template(body_raw_val or "", ctx) if isinstance(body_raw_val, str) else ""
        form_kv: Dict[str, str] = {}
        if body_type in ("FORM_DATA", "FORM_URLENCODED"):
            form_source = params.get("formFields") if params.get("formFields") else body_raw_val
            form_kv = self._parse_kv_pairs(form_source, ctx)

        dedup_key = json.dumps(
            {
                "m": method,
                "u": url,
                "q": sorted(query_params.items()),
                "bt": body_type,
                "b": sorted(form_kv.items()) if form_kv else body_raw,
            },
            ensure_ascii=False,
            sort_keys=True,
        )
        if params.get("dedupUrl", True) and dedup_key in self.seen_urls:
            return 0, f"请求已去重跳过: {method} {url}"
        self.seen_urls.add(dedup_key)

        delay_ms = int(params.get("delayMs") or 0)
        if delay_ms > 0:
            await asyncio.sleep(min(delay_ms, 5000) / 1000.0)

        proxy = (params.get("proxy") or "").strip() or None
        timeout_sec = float(params.get("timeoutSec") or 15)
        retries = max(0, int(params.get("retries", 1 if method == "GET" else 0) or 0))
        verify_tls = bool(params.get("verifyTls", True))

        has_content_type = any(k.lower() == "content-type" for k in headers)
        req_kwargs: Dict[str, Any] = {"headers": headers, "cookies": cookies, "params": query_params}
        if body_type == "JSON" and body_raw:
            if not has_content_type:
                headers["Content-Type"] = "application/json; charset=utf-8"
            req_kwargs["content"] = body_raw.encode("utf-8")
        elif body_type == "RAW" and body_raw:
            raw_ct = str(params.get("rawContentType") or "").strip()
            if raw_ct and not has_content_type:
                headers["Content-Type"] = raw_ct
            req_kwargs["content"] = body_raw.encode("utf-8")
        elif body_type == "FORM_URLENCODED" and form_kv:
            req_kwargs["data"] = form_kv
        elif body_type == "FORM_DATA" and form_kv:
            # 真实 multipart/form-data：移除手写 Content-Type 以避免破坏 httpx 自动生成的 boundary
            headers = {k: v for k, v in headers.items() if k.lower() != "content-type"}
            req_kwargs["headers"] = headers
            req_kwargs["files"] = [(k, (None, v)) for k, v in form_kv.items()]

        last_err = None
        resp = None
        async with httpx.AsyncClient(verify=verify_tls, proxy=proxy, timeout=timeout_sec, follow_redirects=True) as client:
            for attempt in range(retries + 1):
                try:
                    resp = await client.request(method, url, **req_kwargs)
                    if resp.status_code in (429, 500, 502, 503, 504) and attempt < retries:
                        last_err = RuntimeError(f"HTTP {resp.status_code}")
                        await asyncio.sleep(0.3 * (attempt + 1))
                        continue
                    break
                except Exception as ex:
                    resp = None
                    last_err = ex
                    if attempt < retries:
                        await asyncio.sleep(0.3 * (attempt + 1))
        if resp is None:
            raise RuntimeError(f"HTTP 请求失败 ({url}): {type(last_err).__name__} {last_err}".strip()) from last_err
        resp.raise_for_status()

        if persist_cookies and resp.cookies:
            for ck, cv in resp.cookies.items():
                self.cookie_jar[ck] = cv
        ctx["status_code"] = resp.status_code
        ctx["response_headers"] = dict(resp.headers)
        ctx["cookies"] = dict(self.cookie_jar)
        ctx.response_bytes = resp.content
        ctx["last_response"] = resp.text

        extractors = params.get("extractors") or []
        if isinstance(extractors, str):
            extractors = json.loads(extractors) if extractors.strip() else []

        extracted_map: Dict[str, Any] = {}
        count = 0
        tables = {}
        for ext in extractors:
            name = ext.get("name")
            if not name:
                continue
            val = extract_values(resp.text, ext.get("mode", "CSS"), ext.get("expr", ""), bool(ext.get("multiple", True)), tables=tables, base_url=str(resp.url))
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

        # Keep web content out of SQL syntax, even with quotes and template delimiters.
        if "{{rowsJsonHex}}" in sql_tpl:
            if not self.extracted_outputs:
                raise ValueError("缺少可写入的采集记录")
            encoded = json.dumps(self.extracted_outputs, ensure_ascii=False).encode("utf-8").hex()
            sql_tpl = sql_tpl.replace("{{rowsJsonHex}}", encoded)
        sqls: List[str] = []
        if iterate_var and isinstance(ctx.get(iterate_var), list):
            for idx, item in enumerate(ctx[iterate_var]):
                sub_ctx = {**ctx, "item": item, "idx": idx}
                sqls.append(render_template(sql_tpl, sub_ctx))
        else:
            sqls.append(render_template(sql_tpl, ctx))

        result_var = (params.get("resultVar") or "").strip()
        rows = []
        queried = False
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
                if data.get("type") == "QUERY":
                    queried = True
                    if result_var:
                        rows.extend(data["rows"])
                    affected += len(data["rows"])
                else:
                    affected += int(data["affectedRows"])
        message = f"在数据源 #{ds_id} 执行 {len(sqls)} 条 SQL，影响/返回 {affected} 行"
        if result_var and (queried or not sqls):
            ctx[result_var] = rows
            message += f"，结果变量 {result_var} 共 {len(rows)} 条"
        return affected, message

    def _exec_oss(self, params: Dict[str, Any], ctx: FlowContext, dry_run: bool) -> tuple[int, str]:
        action = (params.get("action") or "UPLOAD").upper()
        bucket = params.get("bucket") or "datacollect-files"
        object_key = render_template(params.get("objectKey") or "spider/output.json", ctx)
        if dry_run:
            return 0, f"[调试模式] 跳过 OSS {action}: {bucket}/{object_key}"

        mode = (params.get("contentMode") or "TEMPLATE").upper()
        if action != "DELETE" and mode == "RAW" and ctx.response_bytes is None:
            raise ValueError("没有可上传的原始响应，请先执行 HTTP 请求并检查 URL 去重设置")

        client = self._get_minio()
        if not client.bucket_exists(bucket):
            client.make_bucket(bucket)
        if action == "DELETE":
            client.remove_object(bucket, object_key)
            return 1, f"已从 OSS 删除: {bucket}/{object_key}"

        if mode == "RAW":
            raw = ctx.response_bytes
        elif mode == "TEMPLATE":
            content = render_template(params.get("content") or "{{last_response}}", ctx)
            raw = content.encode("utf-8") if isinstance(content, str) else json.dumps(content, ensure_ascii=False).encode("utf-8")
        else:
            raise ValueError(f"不支持的 OSS 内容来源: {mode}")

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
