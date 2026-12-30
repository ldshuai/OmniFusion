"""Pytest fixtures and CLI options for OmniFusion Potato evaluation."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Generator

import pytest
from dotenv import load_dotenv

from adapters.cleanup import CleanupRegistry
from adapters.omnifusion_runner import Capabilities, OmniFusionClient

EVAL_ROOT = Path(__file__).resolve().parent.parent
ARTIFACTS_DIR = EVAL_ROOT / "artifacts"
TRACES_LATEST = ARTIFACTS_DIR / "traces_latest.jsonl"
FAILED_TRACES = ARTIFACTS_DIR / "failed_traces.jsonl"

load_dotenv(EVAL_ROOT / ".env")


def pytest_addoption(parser: pytest.Parser) -> None:
    group = parser.getgroup("omnifusion-eval")
    group.addoption(
        "--omni-base-url",
        action="store",
        default=os.getenv("OMNI_BASE_URL", "http://127.0.0.1:18080/api"),
        help="OmniFusion API base URL (default: http://127.0.0.1:18080/api).",
    )
    group.addoption(
        "--omni-model-id",
        action="store",
        default=os.getenv("OMNI_MODEL_ID") or None,
        help="Optional modelId override for evaluation runs.",
    )
    group.addoption(
        "--run-write-cases",
        action="store_true",
        default=False,
        help="Enable controlled eval_tmp_* write cases (skipped by default for safety).",
    )
    group.addoption(
        "--keep-eval-resources",
        action="store_true",
        default=False,
        help="Skip deleting eval_tmp_* conversations/projects/resources after tests.",
    )


@pytest.fixture(scope="session")
def omni_base_url(request: pytest.FixtureRequest) -> str:
    return str(request.config.getoption("--omni-base-url"))


@pytest.fixture(scope="session")
def omni_model_id(request: pytest.FixtureRequest) -> str | None:
    val = request.config.getoption("--omni-model-id")
    return str(val) if val else None


@pytest.fixture(scope="session")
def run_write_cases(request: pytest.FixtureRequest) -> bool:
    return bool(request.config.getoption("--run-write-cases"))


@pytest.fixture(scope="session")
def admin_client(omni_base_url: str) -> OmniFusionClient:
    try:
        return OmniFusionClient(
            omni_base_url,
            username=os.getenv("OMNI_ADMIN_USER"),
            password=os.getenv("OMNI_ADMIN_PASS"),
            timeout_sec=int(os.getenv("OMNI_RUN_TIMEOUT_SEC", "180")),
        )
    except Exception as exc:
        pytest.skip(f"OmniFusion service unavailable or auth failed ({omni_base_url}): {exc}")


@pytest.fixture(scope="session")
def capabilities(admin_client: OmniFusionClient) -> Capabilities:
    return admin_client.probe_capabilities()


@pytest.fixture(scope="session")
def normal_user_client(omni_base_url: str, capabilities: Capabilities) -> OmniFusionClient | None:
    if capabilities.auth_mode == "shared-workspace":
        return None
    user = os.getenv("OMNI_USER_USER")
    pwd = os.getenv("OMNI_USER_PASS")
    if not user or not pwd:
        return None
    return OmniFusionClient(
        omni_base_url,
        username=user,
        password=pwd,
        timeout_sec=int(os.getenv("OMNI_RUN_TIMEOUT_SEC", "180")),
    )


@pytest.fixture(scope="session")
def eval_cleanup(
    request: pytest.FixtureRequest, admin_client: OmniFusionClient
) -> Generator[CleanupRegistry | None, None, None]:
    if request.config.getoption("--keep-eval-resources"):
        yield None
        return
    registry = CleanupRegistry(admin_client.base_url, admin_client.headers)
    yield registry
    registry.cleanup_all()
