"""Seed the native DeerFlow stores once. Never overwrite operator edits."""
import os
from pathlib import Path
import shutil
import tempfile
from uuid import UUID

SKILLS_SEED = Path("/opt/skills.seed")
EXTENSIONS_SEED = Path("/opt/extensions.seed.json")
HOME = Path(os.environ["DEER_FLOW_HOME"])
EXTENSIONS = Path(os.environ["DEER_FLOW_EXTENSIONS_CONFIG_PATH"])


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
            target = dest / skill.parent.name
            if not target.exists():
                with tempfile.TemporaryDirectory(dir=dest) as tmp:
                    shutil.copytree(skill.parent, Path(tmp) / "skill")
                    (Path(tmp) / "skill").rename(target)
        marker.touch()


if __name__ == "__main__":
    prepare()
    os.execvp("python", ["python", "-m", "uvicorn", "app.gateway.app:app",
                         "--host", "0.0.0.0", "--port", "8001"])
