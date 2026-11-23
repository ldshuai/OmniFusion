import ast
import contextlib
import datetime
import decimal
import io
import json
import math
import re
import statistics
import time
from typing import Any, Dict, List, Optional, Tuple

FORBIDDEN_IMPORTS = {
    "os", "sys", "subprocess", "shutil", "socket", "ctypes", "importlib",
    "pathlib", "pickle", "marshal", "pty", "fcntl", "signal", "multiprocessing",
    "threading", "http", "urllib", "requests", "httpx", "builtins",
}

FORBIDDEN_CALLS = {
    "eval", "exec", "compile", "__import__", "open", "input", "breakpoint",
    "globals", "locals", "vars", "getattr", "setattr", "delattr", "dir",
}

SAFE_BUILTINS = {
    "abs": abs, "all": all, "any": any, "bool": bool, "dict": dict,
    "enumerate": enumerate, "filter": filter, "float": float, "frozenset": frozenset,
    "int": int, "isinstance": isinstance, "len": len, "list": list, "map": map,
    "max": max, "min": min, "pow": pow, "print": print, "range": range,
    "reversed": reversed, "round": round, "set": set, "slice": slice,
    "sorted": sorted, "str": str, "sum": sum, "tuple": tuple, "zip": zip,
    "None": None, "True": True, "False": False,
    "ValueError": ValueError, "TypeError": TypeError, "KeyError": KeyError,
}

ALLOWED_MODULES = {
    "math": math,
    "json": json,
    "re": re,
    "datetime": datetime,
    "statistics": statistics,
    "decimal": decimal,
}


def _safe_import(name: str, globals=None, locals=None, fromlist=(), level=0):
    root = name.split(".")[0]
    if root not in ALLOWED_MODULES:
        raise ImportError(f"安全策略禁止导入模块: {name}")
    return ALLOWED_MODULES[root]


def _annotation_to_str(node: Optional[ast.AST]) -> str:
    if node is None:
        return "Any"
    try:
        return ast.unparse(node)
    except Exception:
        return "Any"


def _parse_docstring_params(docstring: Optional[str]) -> Tuple[str, Dict[str, str]]:
    """同时支持 Google 风格 (Args:) 与 Sphinx 风格 (:param name:) 业务描述提取"""
    if not docstring:
        return "", {}
    lines = [line.rstrip() for line in docstring.strip().splitlines()]
    summary_lines: List[str] = []
    param_docs: Dict[str, str] = {}
    in_args = False

    for line in lines:
        stripped = line.strip()
        if re.match(r"^(Args|Parameters|Params)\s*:\s*$", stripped, re.IGNORECASE):
            in_args = True
            continue
        if re.match(r"^(Returns|Return|Raises|Yields|Example|Examples)\s*:\s*$", stripped, re.IGNORECASE):
            in_args = False
            continue
        m_sphinx = re.match(r"^:param\s+(?:[\w\[\],\s]+\s+)?(\w+)\s*:\s*(.+)$", stripped)
        if m_sphinx:
            param_docs[m_sphinx.group(1)] = m_sphinx.group(2).strip()
            continue
        if in_args:
            m_google = re.match(r"^(\w+)\s*(?:\([^)]*\))?\s*:\s*(.+)$", stripped)
            if m_google:
                param_docs[m_google.group(1)] = m_google.group(2).strip()
                continue
        elif not stripped.startswith(":"):
            if stripped:
                summary_lines.append(stripped)

    return " ".join(summary_lines).strip(), param_docs


def _validate_ast_security(tree: ast.AST) -> List[str]:
    errors: List[str] = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                root = alias.name.split(".")[0]
                if root in FORBIDDEN_IMPORTS or root not in ALLOWED_MODULES:
                    errors.append(f"禁止导入非白名单模块: {alias.name}（允许: {', '.join(sorted(ALLOWED_MODULES))}）")
        elif isinstance(node, ast.ImportFrom):
            root = (node.module or "").split(".")[0]
            if root in FORBIDDEN_IMPORTS or root not in ALLOWED_MODULES:
                errors.append(f"禁止从非白名单模块导入: {node.module}")
        elif isinstance(node, ast.Call):
            if isinstance(node.func, ast.Name) and node.func.id in FORBIDDEN_CALLS:
                errors.append(f"安全校验拦截危险函数调用: {node.func.id}()")
            elif isinstance(node.func, ast.Attribute) and node.func.attr.startswith("__"):
                errors.append(f"安全校验拦截双下划线属性调用: .{node.func.attr}")
        elif isinstance(node, ast.Attribute) and node.attr.startswith("__"):
            errors.append(f"安全校验拦截双下划线属性访问: .{node.attr}")
    return errors


def parse_python_function(code: str) -> Dict[str, Any]:
    errors: List[str] = []
    warnings: List[str] = []
    if not code or not code.strip():
        return {
            "valid": False,
            "errors": ["函数代码不能为空"],
            "warnings": [],
            "function_name": "",
            "description": "",
            "return_type": "Any",
            "params": [],
        }
    try:
        tree = ast.parse(code)
    except SyntaxError as e:
        return {
            "valid": False,
            "errors": [f"Python 语法错误 (第 {e.lineno} 行): {e.msg}"],
            "warnings": [],
            "function_name": "",
            "description": "",
            "return_type": "Any",
            "params": [],
        }

    errors.extend(_validate_ast_security(tree))

    func_defs = [n for n in tree.body if isinstance(n, ast.FunctionDef)]
    if not func_defs:
        errors.append("必须至少定义一个顶层 Python 函数 (def func_name(...):)")
        return {
            "valid": False,
            "errors": errors,
            "warnings": warnings,
            "function_name": "",
            "description": "",
            "return_type": "Any",
            "params": [],
        }

    fn = func_defs[0]
    docstring = ast.get_docstring(fn)
    summary, param_docs = _parse_docstring_params(docstring)
    return_type = _annotation_to_str(fn.returns)

    args = fn.args
    positional = list(args.posonlyargs) + list(args.args)
    defaults = list(args.defaults)
    default_offset = len(positional) - len(defaults)

    params: List[Dict[str, Any]] = []
    for idx, arg in enumerate(positional):
        p_name = arg.arg
        p_type = _annotation_to_str(arg.annotation)
        has_default = idx >= default_offset
        default_val: Any = None
        if has_default:
            d_node = defaults[idx - default_offset]
            try:
                default_val = ast.literal_eval(d_node)
            except Exception:
                default_val = ast.unparse(d_node)
        p_desc = param_docs.get(p_name, "")
        if arg.annotation is None:
            warnings.append(f"参数 `{p_name}` 缺少类型注解，已默认为 Any")
        if not p_desc:
            warnings.append(f"参数 `{p_name}` 缺少业务描述（建议在 docstring Args: 中补充）")
        params.append({
            "name": p_name,
            "type": p_type,
            "description": p_desc,
            "required": not has_default,
            "default": default_val,
        })

    for kw_arg, kw_def in zip(args.kwonlyargs, args.kw_defaults):
        p_name = kw_arg.arg
        p_type = _annotation_to_str(kw_arg.annotation)
        has_default = kw_def is not None
        default_val = None
        if has_default:
            try:
                default_val = ast.literal_eval(kw_def)
            except Exception:
                default_val = ast.unparse(kw_def)
        p_desc = param_docs.get(p_name, "")
        params.append({
            "name": p_name,
            "type": p_type,
            "description": p_desc,
            "required": not has_default,
            "default": default_val,
        })

    return {
        "valid": len(errors) == 0,
        "errors": errors,
        "warnings": warnings,
        "function_name": fn.name,
        "description": summary or fn.name,
        "return_type": return_type,
        "params": params,
    }


def _coerce_arg(value: Any, type_str: str) -> Any:
    if value is None:
        return None
    t = (type_str or "").lower()
    try:
        if t in ("int", "integer"):
            return int(float(value)) if isinstance(value, str) else int(value)
        if t in ("float", "number", "double"):
            return float(value)
        if t in ("bool", "boolean"):
            if isinstance(value, bool):
                return value
            return str(value).strip().lower() in ("true", "1", "yes")
        if t == "str":
            return str(value)
        if t.startswith("list") or t.startswith("dict"):
            if isinstance(value, str):
                return json.loads(value)
    except Exception:
        return value
    return value


def exec_python_function(code: str, args: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    parsed = parse_python_function(code)
    if not parsed["valid"]:
        raise ValueError("; ".join(parsed["errors"]))

    fn_name = parsed["function_name"]
    input_args = dict(args or {})
    coerced: Dict[str, Any] = {}
    for p in parsed["params"]:
        p_name = p["name"]
        if p_name in input_args:
            coerced[p_name] = _coerce_arg(input_args[p_name], p["type"])
        elif p["required"]:
            raise ValueError(f"缺少必填参数: {p_name}")

    safe_globals: Dict[str, Any] = {
        "__builtins__": {**SAFE_BUILTINS, "__import__": _safe_import},
        **ALLOWED_MODULES,
    }
    safe_locals: Dict[str, Any] = {}
    stdout_buf = io.StringIO()
    t0 = time.perf_counter()
    with contextlib.redirect_stdout(stdout_buf):
        exec(compile(code, "<ontology_func>", "exec"), safe_globals, safe_locals)
        fn = safe_locals.get(fn_name) or safe_globals.get(fn_name)
        if not callable(fn):
            raise ValueError(f"未找到可执行函数: {fn_name}")
        result = fn(**coerced)
    duration_ms = int((time.perf_counter() - t0) * 1000)

    # 确保返回值可 JSON 序列化
    try:
        json.dumps(result, ensure_ascii=False)
        safe_result = result
    except TypeError:
        safe_result = str(result)

    return {
        "function_name": fn_name,
        "result": safe_result,
        "stdout": stdout_buf.getvalue(),
        "duration_ms": duration_ms,
    }
