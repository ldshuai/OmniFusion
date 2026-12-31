"""Seed the native DeerFlow stores once. Never overwrite operator edits."""
from collections.abc import Mapping, Sequence
import hashlib
import json
import logging
import os
from pathlib import Path
import shutil
import tempfile
from uuid import UUID

SKILLS_SEED = Path("/opt/skills.seed")
EXTENSIONS_SEED = Path("/opt/extensions.seed.json")
HOME = Path(os.environ["DEER_FLOW_HOME"])
EXTENSIONS = Path(os.environ["DEER_FLOW_EXTENSIONS_CONFIG_PATH"])

logger = logging.getLogger("omni.prepare")


GIS_SKILLS = ("omni-gis-vector", "omni-gis-raster", "omni-gis-qgis-map")
GIS_AGENTS = ("data-governance", "data-governance-private")
GIS_TOOLS = frozenset(("sandbox_stage_inputs", "sandbox_execute", "sandbox_job_status", "sandbox_publish_outputs"))
SQL_ANALYST_SKILLS = ("omni-sql-analyst",)
SQL_ANALYST_SUBAGENT = "sql-analyst"
SQL_ANALYST_TOOL_GROUPS = ("file:read", "file:write", "bash")


def _replace_config(path, text):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False, mode="w", encoding="utf-8") as tmp:
        tmp.write(text)
    try:
        shutil.copymode(path, tmp.name)
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


# Only upgrade the exact phase-5 seed. Operator-authored skills stay intact.
GIS_V1 = {
    "omni-gis-qgis-map": "ff0dffdebfe596704f8831361444df7b3b9b0c390e66bf25ab95dc7f8f74d73a",
    "omni-gis-raster": "d577618b841801e121c712e847bc08e02ab835ad0c2b2c2a308cc03bd4c09ced",
    "omni-gis-vector": "d8607246c3d92afed6df763beaec24888e2556f9de0e7cf5d0c999896dac3972",
}


def _upgrade_postgis(user):
    marker = user / ".omni-gis-skills-v2"
    if marker.exists() or not (user / ".omni-gis-skills-v1").exists():
        return
    for name, digest in GIS_V1.items():
        current = user / "skills/custom" / name / "SKILL.md"
        if current.is_file() and hashlib.sha256(current.read_bytes()).hexdigest() == digest:
            _replace_config(current, (SKILLS_SEED / name / "SKILL.md").read_text(encoding="utf-8"))
    for name in GIS_AGENTS:
        soul = user / "agents" / name / "SOUL.md"
        if soul.is_file():
            text = soul.read_text(encoding="utf-8")
            updated = text.replace("GIS 仅支持文件，", "GIS 支持文件和授权 PostGIS，空间表写回用 omni-gis-vector 和专用沙箱工具，禁止委派给只读 SQL 助手。")
            if updated != text:
                _replace_config(soul, updated)
    marker.touch()


def _upgrade_gis(user):
    import yaml

    marker = user / ".omni-gis-skills-v1"
    if marker.exists():
        return
    paths = [user / "agents" / name / "config.yaml" for name in GIS_AGENTS]
    # First installation creates the two agents in separate import requests.
    if not all(path.is_file() for path in paths):
        return
    updates = {}
    for path in paths:
        config = yaml.safe_load(path.read_text(encoding="utf-8"))
        if not isinstance(config, dict):
            raise ValueError(f"Invalid governance agent config: {path.name}")
        allowed = config.get("skills")
        if allowed is None:
            continue  # Native null means all enabled skills. Do not narrow a customized agent.
        if not isinstance(allowed, list):
            raise ValueError("Expected an agent skill list")
        missing = [name for name in GIS_SKILLS if name not in allowed]
        if missing:
            config["skills"] = [*allowed, *missing]
            updates[path] = yaml.safe_dump(config, allow_unicode=True, sort_keys=False)

    extensions = json.loads(EXTENSIONS.read_text(encoding="utf-8"))
    registry = extensions.setdefault("skills", {})
    if not isinstance(registry, dict):
        raise ValueError("Expected an extension skill registry")
    if any(name not in registry for name in GIS_SKILLS):
        for name in GIS_SKILLS:
            registry.setdefault(name, {"enabled": True})
        updates[EXTENSIONS] = json.dumps(extensions, ensure_ascii=False, indent=2) + "\n"

    dest = user / "skills/custom"
    dest.mkdir(parents=True, exist_ok=True)
    for name in GIS_SKILLS:
        target = dest / name
        if not target.exists():
            with tempfile.TemporaryDirectory(dir=dest) as tmp:
                shutil.copytree(SKILLS_SEED / name, Path(tmp) / "skill")
                (Path(tmp) / "skill").rename(target)
        if not (target / "SKILL.md").is_file():
            raise ValueError(f"Incomplete GIS skill: {name}")
    for path, text in updates.items():
        _replace_config(path, text)
    marker.touch()


def _upgrade_sql_analyst(user):
    import yaml

    marker = user / ".omni-sql-analyst-v1"
    if marker.exists():
        return
    paths = [user / "agents" / name / "config.yaml" for name in GIS_AGENTS]
    if not all(path.is_file() for path in paths):
        return

    updates = {}
    for path in paths:
        config = yaml.safe_load(path.read_text(encoding="utf-8"))
        if not isinstance(config, dict):
            raise ValueError(f"Invalid governance agent config: {path.name}")
        changed = False
        allowed_subagents = config.get("allowed_subagents")
        if allowed_subagents is None:
            config["allowed_subagents"] = [SQL_ANALYST_SUBAGENT]
            changed = True
        elif isinstance(allowed_subagents, list) and SQL_ANALYST_SUBAGENT not in allowed_subagents:
            config["allowed_subagents"] = [*allowed_subagents, SQL_ANALYST_SUBAGENT]
            changed = True
        if changed:
            updates[path] = yaml.safe_dump(config, allow_unicode=True, sort_keys=False)

    extensions = json.loads(EXTENSIONS.read_text(encoding="utf-8"))
    registry = extensions.setdefault("skills", {})
    if not isinstance(registry, dict):
        raise ValueError("Expected an extension skill registry")
    if any(name not in registry for name in SQL_ANALYST_SKILLS):
        for name in SQL_ANALYST_SKILLS:
            registry.setdefault(name, {"enabled": True})
        updates[EXTENSIONS] = json.dumps(extensions, ensure_ascii=False, indent=2) + "\n"

    dest = user / "skills/custom"
    dest.mkdir(parents=True, exist_ok=True)
    for name in SQL_ANALYST_SKILLS:
        target = dest / name
        if not target.exists():
            with tempfile.TemporaryDirectory(dir=dest) as tmp:
                shutil.copytree(SKILLS_SEED / name, Path(tmp) / "skill")
                (Path(tmp) / "skill").rename(target)
        if not (target / "SKILL.md").is_file():
            raise ValueError(f"Incomplete SQL analyst skill: {name}")

    for path, text in updates.items():
        _replace_config(path, text)
    marker.touch()


def _refresh_sql_analyst_skill(user, marker_name):
    marker = user / marker_name
    if marker.exists():
        return
    if not (user / ".omni-sql-analyst-v1").exists():
        return
    dest = user / "skills/custom"
    dest.mkdir(parents=True, exist_ok=True)
    for name in SQL_ANALYST_SKILLS:
        seed_skill = SKILLS_SEED / name / "SKILL.md"
        if not seed_skill.is_file():
            continue
        target_dir = dest / name
        target_dir.mkdir(parents=True, exist_ok=True)
        _replace_config(target_dir / "SKILL.md", seed_skill.read_text(encoding="utf-8"))
    marker.touch()


def prepare(owner=None):
    EXTENSIONS.parent.mkdir(parents=True, exist_ok=True)
    if not EXTENSIONS.exists():
        with tempfile.NamedTemporaryFile(dir=EXTENSIONS.parent, delete=False) as tmp:
            tmp.write(EXTENSIONS_SEED.read_bytes())
        try:
            os.link(tmp.name, EXTENSIONS)
        finally:
            Path(tmp.name).unlink()

    owner = owner or os.environ.get("OMNI_AGENT_OWNER")
    if not owner:
        return  # Initial setup runs before the platform account exists.
    user = HOME / "users" / str(UUID(owner))
    marker = user / ".omni-native-skills-v1"
    if not marker.exists() and (user / "agents/data-governance/config.yaml").is_file():
        dest = user / "skills/custom"
        dest.mkdir(parents=True, exist_ok=True)
        for skill in sorted(SKILLS_SEED.glob("*/SKILL.md")):
            if skill.parent.name in GIS_SKILLS or skill.parent.name in SQL_ANALYST_SKILLS:
                continue
            target = dest / skill.parent.name
            if not target.exists():
                with tempfile.TemporaryDirectory(dir=dest) as tmp:
                    shutil.copytree(skill.parent, Path(tmp) / "skill")
                    (Path(tmp) / "skill").rename(target)
        marker.touch()
    if os.getenv("GIS_ENABLED", "false").lower() == "true":
        _upgrade_gis(user)
        _upgrade_postgis(user)
    if os.getenv("SQL_ANALYST_ENABLED", "false").lower() == "true":
        _upgrade_sql_analyst(user)
        _refresh_sql_analyst_skill(user, ".omni-sql-analyst-v2")
        _refresh_sql_analyst_skill(user, ".omni-sql-analyst-v3")


def _parse_max_promoted(raw: str | None, default: int = 20) -> int:
    if not raw:
        return default
    try:
        val = int(raw.strip())
    except ValueError:
        return default
    return max(1, min(100, val))


def apply_thread_tool_promotion_patch() -> bool:
    """Keep tool_search promotions across turns within the same thread (bounded LRU).

    Controlled via env vars:
      - OMNI_TOOL_PROMOTION_SCOPE: 'thread' (default) or 'turn' (disable patch)
      - OMNI_TOOL_PROMOTION_MAX: max retained tools per thread (default 20, range 1..100)

    Fail-safe: if DeerFlow internals change on upgrade, logs a warning and falls back
    to native turn-scoped behavior without blocking gateway startup.
    """
    scope = os.environ.get("OMNI_TOOL_PROMOTION_SCOPE", "thread").strip().lower()
    if scope != "thread":
        logger.info("Omni tool promotion adapter disabled (OMNI_TOOL_PROMOTION_SCOPE=%s)", scope)
        return False

    max_tools = _parse_max_promoted(os.environ.get("OMNI_TOOL_PROMOTION_MAX"), default=20)
    try:
        from deerflow.agents.middlewares import deferred_tool_filter_middleware as mod

        cls = mod.DeferredToolFilterMiddleware
        if getattr(cls, "_omni_thread_promotion_patched", False):
            return True

        orig_turn_state_update = cls._turn_state_update
        orig_promoted = cls._promoted
        genuine_user_turn_id = mod.genuine_user_turn_id

        def _cap_names(names: Sequence[object], allowed: frozenset[str]) -> list[str]:
            deduped = list(dict.fromkeys(n for n in names if isinstance(n, str) and n in allowed))
            return deduped[-max_tools:] if len(deduped) > max_tools else deduped

        def _patched_turn_state_update(self, state):
            turn_id = genuine_user_turn_id(list((state or {}).get("messages") or []))
            if not self._deferred or not self._catalog_hash or turn_id is None:
                return orig_turn_state_update(self, state)
            promoted = (state or {}).get("promoted")
            if isinstance(promoted, Mapping) and promoted.get("catalog_hash") == self._catalog_hash:
                raw_names = promoted.get("names")
                valid_names = (
                    _cap_names(raw_names, self._deferred)
                    if isinstance(raw_names, Sequence) and not isinstance(raw_names, (str, bytes))
                    else []
                )
                if promoted.get("turn_id") == turn_id and raw_names == valid_names:
                    return None
                return {
                    "promoted": {
                        "catalog_hash": self._catalog_hash,
                        "names": valid_names,
                        "turn_id": turn_id,
                    }
                }
            return {
                "promoted": {
                    "catalog_hash": self._catalog_hash,
                    "names": [],
                    "turn_id": turn_id,
                }
            }

        def _patched_promoted(self, state):
            promoted = (state or {}).get("promoted")
            if not isinstance(promoted, Mapping) or not self._promotion_is_current(state, promoted):
                return set()
            raw_names = promoted.get("names")
            if isinstance(raw_names, Sequence) and not isinstance(raw_names, (str, bytes)):
                return set(_cap_names(raw_names, self._deferred))
            return set()

        cls._turn_state_update = _patched_turn_state_update
        cls._promoted = _patched_promoted
        cls._omni_thread_promotion_patched = True
        print(
            f"[omni.prepare] Applied thread-scoped deferred tool promotion patch (max_tools={max_tools})",
            flush=True,
        )
        return True
    except Exception as exc:  # noqa: BLE001
        print(
            f"[omni.prepare] WARNING: Could not apply thread tool promotion patch ({exc}); using native DeerFlow behavior.",
            flush=True,
        )
        return False


def apply_gis_scope():
    """Narrow the shared MCP cache before DeerFlow builds tool_search and skill indexes."""
    from contextvars import ContextVar
    from functools import wraps

    import deerflow.tools as tools
    from deerflow.tools import tools as implementation
    from deerflow.agents.lead_agent import agent, prompt
    from deerflow.runtime.secret_context import extract_request_secrets
    from deerflow.runtime.user_context import resolve_config_user_id

    if getattr(agent._assemble_lead_agent, "_omni_gis", False):
        return
    owner = os.environ.get("OMNI_AGENT_OWNER")
    enabled = os.getenv("GIS_ENABLED", "false").lower() == "true"
    # Each assembly has its own view. Never mutate cached tools, agent objects or shared skills.
    scope = ContextVar("omni_gis_scope", default=None)
    assemble = agent._assemble_lead_agent
    original_skills = agent._available_skill_names
    original_tools = tools.get_available_tools

    @wraps(assemble)
    def scoped_assembly(config, *, app_config, skill_storage=None):
        cfg = agent._get_runtime_config(config)
        user = resolve_config_user_id(config)
        secrets = extract_request_secrets(config.get("context"))
        allowed = frozenset()
        if (enabled and owner and user == owner and cfg.get("agent_name") in GIS_AGENTS
                and not cfg.get("is_subagent") and not cfg.get("is_bootstrap")
                and secrets.get("omni_tool_token") and secrets.get("omni_request_id")):
            allowed = GIS_TOOLS.intersection(secrets.get("omni_gis_scope", "").split(","))
        resume = bool(allowed) and secrets.get("omni_gis_resume") == "true"
        if resume:
            allowed = allowed.intersection({"sandbox_job_status", "sandbox_publish_outputs"})
        handle = scope.set((allowed, app_config, user, skill_storage, resume))
        try:
            return assemble(config, app_config=app_config, skill_storage=skill_storage)
        finally:
            scope.reset(handle)

    @wraps(original_skills)
    def scoped_skills(agent_config, is_bootstrap):
        names = original_skills(agent_config, is_bootstrap)
        current = scope.get()
        if current is None or is_bootstrap:
            return names
        allowed, app_config, user, storage, _ = current
        if allowed and getattr(agent_config, "name", None) in GIS_AGENTS:
            return names
        if names is None:
            # A wildcard agent otherwise inherits every custom skill of this Gateway owner.
            if user != owner:
                return None
            names = {s.name for s in prompt.get_enabled_skills_for_config(
                app_config, user_id=user, skill_storage=storage)}
        return names.difference(GIS_SKILLS)

    @wraps(original_tools)
    def scoped_tools(*args, **kwargs):
        current = scope.get()
        allowed = current[0] if current else frozenset()
        result = []
        for tool in original_tools(*args, **kwargs):
            name = tool.name.removeprefix("omni_platform_")
            if current and current[4] and tool.name.startswith("omni_platform_") and name not in allowed:
                continue
            if name in GIS_TOOLS and name not in allowed:
                continue
            result.append(tool)
        return result

    scoped_assembly._omni_gis = True
    agent._assemble_lead_agent = scoped_assembly
    agent._available_skill_names = scoped_skills
    tools.get_available_tools = implementation.get_available_tools = scoped_tools


def apply_sql_analyst_subagent_tool_groups() -> bool:
    """Allow sql-analyst subagent to assemble file:write/bash tools while lead keeps file:read.

    DeerFlow's task_tool inherits parent_tool_groups from the lead agent. Wrapping
    get_available_tools here widens `groups` ONLY during `subagent_enabled=False`
    assembly when `sql-analyst` is active, without modifying upstream DeerFlow.
    """
    if os.getenv("SQL_ANALYST_ENABLED", "false").strip().lower() != "true":
        return False
    try:
        import importlib
        import threading
        from contextvars import ContextVar
        from functools import wraps
        import deerflow.tools as tools_pkg
        from deerflow.tools import tools as tools_impl
        from deerflow.mcp import context_headers as mcp_ctx_headers
        from deerflow.runtime.secret_context import extract_request_secrets
        from deerflow.subagents import executor as subagent_exec_mod
        task_tool_mod = importlib.import_module("deerflow.tools.builtins.task_tool")

        if getattr(tools_pkg.get_available_tools, "_omni_sql_subagent_groups", False):
            return True

        active_subagent: ContextVar[str | None] = ContextVar("omni_active_subagent_type", default=None)
        orig_get_tools = tools_pkg.get_available_tools

        @wraps(orig_get_tools)
        def patched_get_available_tools(*args, **kwargs):
            if kwargs.get("subagent_enabled") is False and active_subagent.get() == SQL_ANALYST_SUBAGENT:
                kwargs = dict(kwargs)
                kwargs["groups"] = list(SQL_ANALYST_TOOL_GROUPS)
            return orig_get_tools(*args, **kwargs)

        patched_get_available_tools._omni_sql_subagent_groups = True
        tools_pkg.get_available_tools = tools_impl.get_available_tools = patched_get_available_tools

        orig_task_coro = task_tool_mod.task_tool.coroutine

        @wraps(orig_task_coro)
        async def tracked_task_coro(*args, **kwargs):
            subagent_type = kwargs.get("subagent_type")
            if subagent_type is None and len(args) >= 3:
                subagent_type = args[2]
            tok = active_subagent.set(subagent_type)
            try:
                return await orig_task_coro(*args, **kwargs)
            finally:
                active_subagent.reset(tok)

        task_tool_mod.task_tool.coroutine = tracked_task_coro

        # Propagate per-request MCP secrets (omni_request_id, omni_tool_token) to sql-analyst
        # subagent runs in memory only (never persisted to checkpoints or prompts).
        secrets_lock = threading.Lock()
        subagent_secrets_by_key: dict[str, dict[str, str]] = {}
        orig_exec_init = subagent_exec_mod.SubagentExecutor.__init__
        orig_aexecute = subagent_exec_mod.SubagentExecutor._aexecute
        orig_request_secrets = mcp_ctx_headers._request_secrets

        @wraps(orig_exec_init)
        def patched_exec_init(self, *args, **kwargs):
            orig_exec_init(self, *args, **kwargs)
            self._omni_secret_keys = []
            cfg = getattr(self, "config", None)
            if getattr(cfg, "name", None) != SQL_ANALYST_SUBAGENT:
                return
            try:
                from langgraph.runtime import get_runtime
                parent_rt = get_runtime()
                parent_secrets = extract_request_secrets(getattr(parent_rt, "context", None))
            except Exception:
                parent_secrets = {}
            if not parent_secrets:
                return
            keys = []
            run_id = getattr(self, "run_id", None)
            trace_id = getattr(self, "deerflow_trace_id", None)
            thread_id = getattr(self, "thread_id", None)
            if run_id:
                keys.append(f"run:{run_id}")
            if trace_id:
                keys.append(f"trace:{trace_id}")
            if thread_id:
                keys.append(f"thread:{thread_id}")
            with secrets_lock:
                for k in keys:
                    subagent_secrets_by_key[k] = dict(parent_secrets)
            self._omni_secret_keys = keys

        @wraps(orig_aexecute)
        async def patched_aexecute(self, *args, **kwargs):
            try:
                return await orig_aexecute(self, *args, **kwargs)
            finally:
                keys = getattr(self, "_omni_secret_keys", None) or []
                if keys:
                    with secrets_lock:
                        for k in keys:
                            subagent_secrets_by_key.pop(k, None)

        @wraps(orig_request_secrets)
        def patched_request_secrets(request):
            found = orig_request_secrets(request)
            if found:
                return found
            runtime = getattr(request, "runtime", None) or mcp_ctx_headers._current_runtime()
            ctx = getattr(runtime, "context", None)
            if isinstance(ctx, Mapping) and ctx.get("is_subagent"):
                candidates = []
                if ctx.get("run_id"):
                    candidates.append(f"run:{ctx['run_id']}")
                if ctx.get("thread_id"):
                    candidates.append(f"thread:{ctx['thread_id']}")
                with secrets_lock:
                    for k in candidates:
                        sec = subagent_secrets_by_key.get(k)
                        if sec:
                            return dict(sec)
            return found

        subagent_exec_mod.SubagentExecutor.__init__ = patched_exec_init
        subagent_exec_mod.SubagentExecutor._aexecute = patched_aexecute
        mcp_ctx_headers._request_secrets = patched_request_secrets
        print(
            "[omni.prepare] Applied sql-analyst subagent tool_groups & MCP secret propagation adapter",
            flush=True,
        )
        return True
    except Exception as exc:  # noqa: BLE001
        print(
            f"[omni.prepare] WARNING: Could not apply sql-analyst tool_groups adapter ({exc})",
            flush=True,
        )
        return False


if __name__ == "__main__":
    prepare()
    apply_thread_tool_promotion_patch()
    apply_gis_scope()
    apply_sql_analyst_subagent_tool_groups()
    import uvicorn

    uvicorn.run("app.gateway.app:app", host="0.0.0.0", port=8001)
