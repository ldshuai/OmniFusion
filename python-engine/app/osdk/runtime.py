from __future__ import annotations

import contextlib
import io
import json
import os
import time
from dataclasses import field, fields, make_dataclass
from types import SimpleNamespace
from typing import Any, Dict, List, Optional

import httpx


class Q:
    """多级嵌套布尔过滤表达式，支持 & (AND) 与 | (OR)"""
    def __init__(self, prop: Optional[str] = None, op: str = "eq", value: Any = None,
                 logic: Optional[str] = None, conditions: Optional[List["Q"]] = None):
        self.prop = prop
        self.op = op
        self.value = value
        self.logic = logic
        self.conditions = conditions or []

    def __and__(self, other: "Q") -> "Q":
        return Q(logic="AND", conditions=[self, other])

    def __or__(self, other: "Q") -> "Q":
        return Q(logic="OR", conditions=[self, other])

    def to_dict(self) -> Dict[str, Any]:
        if self.logic:
            return {"logic": self.logic, "conditions": [c.to_dict() for c in self.conditions]}
        return {"field": self.prop, "op": self.op, "value": self.value}


class ObjectSet:
    def __init__(self, client: "OntologyClient", object_type: str, cls: type):
        self._client = client
        self._object_type = object_type
        self.cls = cls
        self._filter: Optional[Q] = None
        self._keyword: Optional[str] = None
        self._limit: int = 50
        self._offset: int = 0
        self._order_by: Optional[str] = None
        self._order_dir: str = "DESC"

    def _clone(self) -> "ObjectSet":
        c = ObjectSet(self._client, self._object_type, self.cls)
        c._filter = self._filter
        c._keyword = self._keyword
        c._limit = self._limit
        c._offset = self._offset
        c._order_by = self._order_by
        c._order_dir = self._order_dir
        return c

    def where(self, condition: Q) -> "ObjectSet":
        c = self._clone()
        c._filter = condition if c._filter is None else (c._filter & condition)
        return c

    def and_(self, prop: str, op: str, value: Any = None) -> "ObjectSet":
        return self.where(Q(prop, op, value))

    def or_(self, prop: str, op: str, value: Any = None) -> "ObjectSet":
        c = self._clone()
        q = Q(prop, op, value)
        c._filter = q if c._filter is None else (c._filter | q)
        return c

    def search(self, keyword: str) -> "ObjectSet":
        c = self._clone()
        c._keyword = keyword
        return c

    def limit(self, n: int) -> "ObjectSet":
        c = self._clone()
        c._limit = n
        return c

    def take(self, n: int) -> "ObjectSet":
        return self.limit(n)

    def offset(self, n: int) -> "ObjectSet":
        c = self._clone()
        c._offset = n
        return c

    def order_by(self, prop: str, direction: str = "DESC") -> "ObjectSet":
        c = self._clone()
        c._order_by = prop
        c._order_dir = direction
        return c

    def fetch(self) -> List[Any]:
        spec: Dict[str, Any] = {"limit": self._limit, "offset": self._offset}
        if self._filter:
            spec["filter"] = self._filter.to_dict()
        if self._keyword:
            spec["keyword"] = self._keyword
        if self._order_by:
            spec["orderBy"] = self._order_by
            spec["orderDir"] = self._order_dir
        data = self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/query", spec)
        return [self._client._hydrate(self.cls, r) for r in data.get("records", [])]

    def aggregate(self, prop: str) -> Dict[str, Any]:
        spec: Dict[str, Any] = {"limit": 1, "offset": 0, "aggregations": [{"field": prop}]}
        if self._filter:
            spec["filter"] = self._filter.to_dict()
        data = self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/query", spec)
        return data.get("aggregations", {}).get(prop, {})

    def get(self, pk_value: str) -> Any:
        data = self._client._get(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk_value}")
        return self._client._hydrate(self.cls, data)

    def create(self, obj: Any) -> Dict[str, Any]:
        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
        payload = {"pkValue": pk, "title": obj.title or pk, "props": obj.to_props(), "tags": obj.tags}
        return self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}", payload)

    def update(self, obj: Any) -> Dict[str, Any]:
        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
        payload = {"title": obj.title, "props": obj.to_props(), "tags": obj.tags}
        return self._client._put(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk}", payload)

    def delete(self, pk_value: str) -> None:
        self._client._delete(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk_value}")


class UnitOfWork:
    """声明式本地变更容器：在 commit() 前变更仅保留本地"""
    def __init__(self, client: "OntologyClient"):
        self._client = client
        self._ops: List[Dict[str, Any]] = []

    def create(self, obj: Any) -> "UnitOfWork":
        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
        self._ops.append({
            "op": "CREATE_OBJECT", "objectType": obj.__object_type__,
            "pkValue": pk, "title": obj.title or pk, "props": obj.to_props(), "tags": obj.tags
        })
        return self

    def update(self, obj: Any) -> "UnitOfWork":
        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
        self._ops.append({
            "op": "UPDATE_OBJECT", "objectType": obj.__object_type__,
            "pkValue": pk, "title": obj.title, "props": obj.to_props(), "tags": obj.tags
        })
        return self

    def upsert(self, obj: Any) -> "UnitOfWork":
        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
        self._ops.append({
            "op": "UPSERT_OBJECT", "objectType": obj.__object_type__,
            "pkValue": pk, "title": obj.title or pk, "props": obj.to_props(), "tags": obj.tags
        })
        return self

    def delete(self, cls_or_type: Any, pk_value: str) -> "UnitOfWork":
        t_name = cls_or_type if isinstance(cls_or_type, str) else getattr(cls_or_type, "__object_type__", str(cls_or_type))
        self._ops.append({"op": "DELETE_OBJECT", "objectType": t_name, "pkValue": pk_value})
        return self

    def pending_count(self) -> int:
        return len(self._ops)

    def commit(self) -> Dict[str, Any]:
        res = self._client._post(f"/internal/osdk/{self._client.ontology_code}/unit-of-work", {"operations": self._ops})
        self._ops.clear()
        return res


class OntologyClient:
    """内部环境支持无参数初始化，并支持 switch_ontology 动态切换业务本体"""
    def __init__(self, ontology_code: Optional[str] = None, base_url: Optional[str] = None, internal_token: Optional[str] = None):
        self.base_url = (base_url or os.getenv("CORE_SERVICE_URL", "http://core-service:8080")).rstrip("/")
        self.internal_token = internal_token or os.getenv("INTERNAL_TOKEN", "dc-internal-secret-2026")
        self._http = httpx.Client(timeout=20.0, headers={"X-Internal-Token": self.internal_token})
        self.ontology_code = ontology_code or os.getenv("ONTOLOGY_CODE", "_default")
        self.objects = SimpleNamespace()
        self.types = SimpleNamespace()
        self.links = SimpleNamespace()
        self.actions = SimpleNamespace()
        self.functions = SimpleNamespace()
        self._bind_ontology(self.ontology_code)

    def switch_ontology(self, ontology_code: str) -> "OntologyClient":
        self._bind_ontology(ontology_code)
        return self

    def batch(self) -> UnitOfWork:
        return UnitOfWork(self)

    def _bind_ontology(self, code: str) -> None:
        meta = self._get(f"/internal/osdk/meta/{code}")
        self.ontology_code = meta["ontology"]["code"]
        self.ontology_name = meta["ontology"]["name"]
        self.objects = SimpleNamespace()
        self.types = SimpleNamespace()
        self.links = SimpleNamespace()
        self.actions = SimpleNamespace()
        self.functions = SimpleNamespace()
        for ot in meta.get("objectTypes", []):
            api = ot["api_name"]
            prop_fields = [("pk_value", str, ""), ("title", str, ""), ("tags", List[str], field(default_factory=list))]
            for p in ot.get("properties", []):
                pn = p["apiName"]
                if pn not in ("pk_value", "title", "tags"):
                    prop_fields.append((pn, Any, None))
            cls = make_dataclass(api, prop_fields, namespace={
                "__object_type__": api,
                "__pk_field__": ot.get("pk_property", "id"),
                "to_props": lambda self: {
                    k: v for k, v in self.__dict__.items()
                    if not k.startswith("_") and k not in ("pk_value", "title", "tags") and v is not None
                },
            })
            setattr(self.types, api, cls)
            setattr(self.objects, api, ObjectSet(self, api, cls))
        for lt in meta.get("linkTypes", []):
            lapi = lt["api_name"]
            setattr(self.links, lapi, lambda limit=50, offset=0, _l=lapi: self._get(
                f"/internal/osdk/{self.ontology_code}/links/{_l}?limit={limit}&offset={offset}"
            ))
        for act in meta.get("actions", []):
            acode = act["code"]
            setattr(self.actions, acode, lambda _c=acode, **kwargs: self._post(
                f"/internal/osdk/{self.ontology_code}/actions/{_c}", kwargs
            ))
        for fn in meta.get("functions", []):
            fcode = fn["code"]
            setattr(self.functions, fcode, lambda _c=fcode, **kwargs: self._post(
                f"/internal/osdk/{self.ontology_code}/functions/{_c}", kwargs
            ))

    def _hydrate(self, cls: type, row: Dict[str, Any]) -> Any:
        valid_keys = {f.name for f in fields(cls)}
        kwargs: Dict[str, Any] = {
            "pk_value": row.get("pk_value", ""),
            "title": row.get("title", ""),
            "tags": row.get("tags", []),
        }
        for k, v in (row.get("props") or {}).items():
            if k in valid_keys:
                kwargs[k] = v
        return cls(**kwargs)

    def _get(self, path: str) -> Any:
        r = self._http.get(self.base_url + path)
        r.raise_for_status()
        return r.json().get("data")

    def _post(self, path: str, body: Any) -> Any:
        r = self._http.post(self.base_url + path, json=body)
        r.raise_for_status()
        return r.json().get("data")

    def _put(self, path: str, body: Any) -> Any:
        r = self._http.put(self.base_url + path, json=body)
        r.raise_for_status()
        return r.json().get("data")

    def _delete(self, path: str) -> None:
        r = self._http.delete(self.base_url + path)
        r.raise_for_status()


def run_osdk_sandbox(ontology_code: str, code: str) -> Dict[str, Any]:
    """在内部环境运行 OSDK 演示脚本，默认注入 ONTOLOGY_CODE 以支持无参 OntologyClient()"""
    old_env = os.environ.get("ONTOLOGY_CODE")
    os.environ["ONTOLOGY_CODE"] = ontology_code
    stdout_buf = io.StringIO()
    t0 = time.perf_counter()
    try:
        ns: Dict[str, Any] = {
            "OntologyClient": OntologyClient,
            "Q": Q,
            "UnitOfWork": UnitOfWork,
            "json": json,
        }
        with contextlib.redirect_stdout(stdout_buf):
            exec(compile(code, "<osdk_sandbox>", "exec"), ns, ns)
        return {
            "success": True,
            "stdout": stdout_buf.getvalue(),
            "duration_ms": int((time.perf_counter() - t0) * 1000),
        }
    except Exception as e:
        return {
            "success": False,
            "stdout": stdout_buf.getvalue(),
            "error": str(e),
            "duration_ms": int((time.perf_counter() - t0) * 1000),
        }
    finally:
        if old_env is None:
            os.environ.pop("ONTOLOGY_CODE", None)
        else:
            os.environ["ONTOLOGY_CODE"] = old_env
