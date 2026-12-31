"""Run with python3 -m unittest discover -s deploy/deerflow."""
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4


class NativeStoreTest(unittest.TestCase):
    def test_seed_only_platform_owner_and_preserve_edits_and_deletions(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config = home / "config/extensions_config.json"
            owner = str(uuid4())
            other = str(uuid4())
            for user in (owner, other):
                agent = home / "users" / user / "agents/data-governance/config.yaml"
                agent.parent.mkdir(parents=True)
                agent.touch()
            seed = home / "seed"
            for name in ("first", "second"):
                (seed / name).mkdir(parents=True)
                (seed / name / "SKILL.md").write_text("initial")
            template = home / "extensions.seed.json"
            template.write_text("{}")
            with patch.dict(os.environ, DEER_FLOW_HOME=tmp,
                            DEER_FLOW_EXTENSIONS_CONFIG_PATH=str(config), OMNI_AGENT_OWNER=""):
                prepare = runpy.run_path(str(Path(__file__).with_name("prepare.py")))["prepare"]
                with patch.dict(prepare.__globals__, SKILLS_SEED=seed, EXTENSIONS_SEED=template):
                    prepare()
                    self.assertEqual(config.read_text(), "{}")
                    dest = home / "users" / owner / "skills/custom"
                    self.assertFalse(dest.exists())
                    prepare(owner)
                    self.assertFalse((home / "users" / other / "skills").exists())
                    self.assertEqual((dest / "first/SKILL.md").read_text(), "initial")
                    (dest / "first/SKILL.md").write_text("edited")
                    (dest / "second/SKILL.md").unlink()
                    (dest / "second").rmdir()
                    config.write_text('{"mcpServers": {}}')
                    with patch.dict(os.environ, OMNI_AGENT_OWNER=owner):
                        prepare()
                    self.assertEqual((dest / "first/SKILL.md").read_text(), "edited")
                    self.assertFalse((dest / "second").exists())
                    self.assertEqual(config.read_text(), '{"mcpServers": {}}')


class GisUpgradeTest(unittest.TestCase):
    def test_postgis_upgrades_only_original_content(self):
        import hashlib
        with tempfile.TemporaryDirectory() as tmp:
            user = Path(tmp)
            with patch.dict(os.environ, DEER_FLOW_HOME=tmp, DEER_FLOW_EXTENSIONS_CONFIG_PATH=tmp):
                module = runpy.run_path(str(Path(__file__).with_name("prepare.py")))
            (user / ".omni-gis-skills-v1").touch()
            path = user / "skills/custom/omni-gis-vector/SKILL.md"
            path.parent.mkdir(parents=True)
            path.write_text("v1")
            soul = user / "agents/data-governance-private/SOUL.md"
            soul.parent.mkdir(parents=True)
            soul.write_text("定制。GIS 仅支持文件，pending_resume")
            seed = Path(__file__).resolve().parents[2] / "integration/deerflow/agents/skills"
            upgrade = module["_upgrade_postgis"]
            with patch.dict(upgrade.__globals__, SKILLS_SEED=seed,
                            GIS_V1={"omni-gis-vector": hashlib.sha256(b"v1").hexdigest()}):
                upgrade(user)
                self.assertIn("writeDatasourceIds", path.read_text())
                self.assertTrue(soul.read_text().startswith("定制。GIS 支持文件和授权 PostGIS"))
                self.assertTrue((user / ".omni-gis-skills-v2").exists())
                path.write_text("custom")
                upgrade(user)
                self.assertEqual(path.read_text(), "custom")

    def test_upgrade_existing_customizations_and_retry(self):
        import json
        import yaml
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            owner = str(uuid4())
            user = home / "users" / owner
            ext = home / "extensions.json"
            ext.write_text(json.dumps({"skills": {"omni-gis-vector": {"enabled": False}},
                                       "mcpServers": {"omni_platform": {"url": "custom"}}}))
            with patch.dict(os.environ, DEER_FLOW_HOME=tmp, GIS_ENABLED="true",
                            DEER_FLOW_EXTENSIONS_CONFIG_PATH=str(ext), OMNI_AGENT_OWNER=owner):
                module = runpy.run_path(str(Path(__file__).with_name("prepare.py")))
                names = module["GIS_SKILLS"]
                for agent in (*module["GIS_AGENTS"], "other"):
                    folder = user / "agents" / agent
                    folder.mkdir(parents=True)
                    (folder / "config.yaml").write_text(yaml.safe_dump({
                        "name": agent, "skills": ["custom", names[0]], "tool_groups": ["file:read"],
                        "mcp_plugins": ["omni_platform"], "model": "custom",
                        "memory_enabled": agent != "data-governance-private",
                    }))
                    (folder / "SOUL.md").write_text("keep my prompt")
                (user / ".omni-native-skills-v1").write_text("original")
                other = user / "agents/other/config.yaml"
                original = other.read_bytes()
                custom = user / "skills/custom" / names[0] / "SKILL.md"
                custom.parent.mkdir(parents=True)
                custom.write_text("edited")
                prepare = module["prepare"]
                marker = user / ".omni-gis-skills-v1"
                with patch.dict(prepare.__globals__, SKILLS_SEED=home / "missing"):
                    with self.assertRaises(FileNotFoundError):
                        prepare()
                self.assertFalse(marker.exists())
                seed = Path(__file__).resolve().parents[2] / "integration/deerflow/agents/skills"
                with patch.dict(prepare.__globals__, SKILLS_SEED=seed):
                    prepare()
                    self.assertTrue(marker.exists())
                    self.assertEqual(other.read_bytes(), original)
                    self.assertEqual(custom.read_text(), "edited")
                    self.assertEqual((user / ".omni-native-skills-v1").read_text(), "original")
                    for agent in module["GIS_AGENTS"]:
                        folder = user / "agents" / agent
                        cfg = yaml.safe_load((folder / "config.yaml").read_text())
                        self.assertEqual(cfg["skills"], ["custom", *names])
                        self.assertEqual(cfg["tool_groups"], ["file:read"])
                        self.assertEqual(cfg["mcp_plugins"], ["omni_platform"])
                        self.assertEqual(cfg["memory_enabled"], agent != "data-governance-private")
                        self.assertEqual(cfg["model"], "custom")
                        self.assertEqual((folder / "SOUL.md").read_text(), "keep my prompt")
                    registry = json.loads(ext.read_text())
                    self.assertFalse(registry["skills"][names[0]]["enabled"])
                    self.assertEqual(registry["mcpServers"]["omni_platform"]["url"], "custom")
                    self.assertEqual(set(registry["skills"]), set(names))
                    def snapshot():
                        return {p:(p.read_bytes(), p.stat().st_mtime_ns) for p in home.rglob("*") if p.is_file()}
                    before = snapshot()
                    prepare()
                    self.assertEqual(snapshot(), before)


class SqlAnalystUpgradeTest(unittest.TestCase):
    def test_upgrade_sql_analyst_is_idempotent_and_gated(self):
        import json
        import yaml

        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            owner = str(uuid4())
            user = home / "users" / owner
            ext = home / "extensions.json"
            ext.write_text(json.dumps({"skills": {}, "mcpServers": {"omni_platform": {"url": "custom"}}}))
            seed = Path(__file__).resolve().parents[2] / "integration/deerflow/agents/skills"

            for agent in ("data-governance", "data-governance-private"):
                folder = user / "agents" / agent
                folder.mkdir(parents=True)
                (folder / "config.yaml").write_text(yaml.safe_dump({
                    "name": agent,
                    "skills": ["omni-source"],
                    "tool_groups": ["file:read"],
                    "allowed_subagents": [],
                }))
            (user / ".omni-native-skills-v1").write_text("done")

            # Disabled by default: nothing upgraded
            with patch.dict(os.environ, DEER_FLOW_HOME=tmp, SQL_ANALYST_ENABLED="false",
                            DEER_FLOW_EXTENSIONS_CONFIG_PATH=str(ext), OMNI_AGENT_OWNER=owner):
                module = runpy.run_path(str(Path(__file__).with_name("prepare.py")))
                prepare = module["prepare"]
                with patch.dict(prepare.__globals__, SKILLS_SEED=seed):
                    prepare()
            self.assertFalse((user / ".omni-sql-analyst-v1").exists())
            self.assertFalse((user / "skills/custom/omni-sql-analyst").exists())

            # Enabled: upgrades allowed_subagents, skill, and extensions_config idempotently
            with patch.dict(os.environ, DEER_FLOW_HOME=tmp, SQL_ANALYST_ENABLED="true",
                            DEER_FLOW_EXTENSIONS_CONFIG_PATH=str(ext), OMNI_AGENT_OWNER=owner):
                module = runpy.run_path(str(Path(__file__).with_name("prepare.py")))
                prepare = module["prepare"]
                with patch.dict(prepare.__globals__, SKILLS_SEED=seed):
                    prepare()
                    self.assertTrue((user / ".omni-sql-analyst-v1").exists())
                    self.assertTrue((user / "skills/custom/omni-sql-analyst/SKILL.md").is_file())
                    for agent in ("data-governance", "data-governance-private"):
                        cfg = yaml.safe_load((user / "agents" / agent / "config.yaml").read_text())
                        self.assertEqual(cfg["allowed_subagents"], ["sql-analyst"])
                        self.assertEqual(cfg["tool_groups"], ["file:read"])
                    registry = json.loads(ext.read_text())
                    self.assertTrue(registry["skills"]["omni-sql-analyst"]["enabled"])

                    def snapshot():
                        return {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in home.rglob("*") if p.is_file()}

                    before = snapshot()
                    prepare()
                    self.assertEqual(snapshot(), before)
                    self.assertTrue((user / ".omni-sql-analyst-v2").exists())
                    self.assertTrue((user / ".omni-sql-analyst-v3").exists())


class HitlPolicySyncTest(unittest.TestCase):
    def test_mcp_tools_and_config_yaml_hitl_policy_are_in_sync_and_disjoint(self):
        import json
        import yaml

        root = Path(__file__).resolve().parents[2]
        sync_mod = runpy.run_path(str(root / "scripts/sync_hitl_tool_policy.py"))
        self.assertEqual(sync_mod["main"](["--check"]), 0)

        cfg = yaml.safe_load((root / "deploy/deerflow/config.yaml").read_text(encoding="utf-8"))
        hitl = cfg["hitl_approval"]
        self.assertTrue(hitl["enabled"])
        self.assertEqual(hitl["default_mode"], "auto")
        self.assertIn("ask", hitl["allowed_modes"])
        self.assertIn("auto", hitl["allowed_modes"])
        allow = set(hitl["allow_tools"])
        always_ask = set(hitl["always_ask_tools"])
        deny = set(hitl["deny_tools"])
        self.assertFalse(allow & always_ask)
        self.assertFalse(allow & deny)
        self.assertFalse(always_ask & deny)
        self.assertEqual(len(hitl["allow_tools"]), len(allow))
        self.assertEqual(len(hitl["always_ask_tools"]), len(always_ask))

        tools = json.loads((root / "backend-core/src/main/resources/mcp/mcp-tools.json").read_text(encoding="utf-8"))
        self.assertEqual(len(tools), 207)
        for tool in tools:
            policy = tool.get("meta", {}).get("approvalPolicy")
            self.assertIn(policy, ("allow", "auto", "always_ask"))
            prefixed = "omni_platform_" + tool["name"]
            if policy == "allow":
                self.assertIn(prefixed, allow)
            elif policy == "always_ask":
                self.assertIn(prefixed, always_ask)
            else:
                self.assertNotIn(prefixed, allow)
                self.assertNotIn(prefixed, always_ask)
