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
