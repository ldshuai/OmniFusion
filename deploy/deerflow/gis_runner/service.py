"""One provider per Runner process. Health checks never acquire a sandbox."""
import os
import subprocess
from contextlib import asynccontextmanager
from pathlib import Path

import secrets
from uuid import UUID

from fastapi import Depends, FastAPI, Header, HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .jobs import Queue
from .work_volume import WorkVolume, work_root
from .store import Conflict


@asynccontextmanager
async def lifespan(app):
    from deerflow.community.aio_sandbox import AioSandboxProvider
    from deerflow.sandbox.sandbox_provider import hold_sandbox_shutdown_ownership

    if not Path(os.environ["DEER_FLOW_HOST_BASE_DIR"]).is_absolute():
        raise RuntimeError("DEER_FLOW_HOST_BASE_DIR must be an absolute host path")
    work_root()

    class RunnerProvider(WorkVolume, AioSandboxProvider):
        pass

    with hold_sandbox_shutdown_ownership():
        provider = RunnerProvider()
        app.state.provider = provider
        try:
            app.state.queue = Queue(provider)
            try:
                yield
            finally:
                app.state.queue.close()
        finally:
            provider.shutdown()


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/health/ready")
def ready():
    home = Path(os.environ["DEER_FLOW_HOME"])
    if not home.is_dir() or not os.access(home, os.R_OK | os.W_OK | os.X_OK):
        raise HTTPException(503, "DeerFlow home unavailable")
    try:
        subprocess.run(["docker", "version", "--format", "{{.Server.Version}}"],
                       check=True, timeout=3, capture_output=True)
    except (OSError, subprocess.SubprocessError):
        raise HTTPException(503, "Docker unavailable") from None
    return {"status": "ready"}


def authorize(authorization: str = Header(default="")):
    token = os.environ.get("GIS_RUNNER_TOKEN", "")
    if not token or not secrets.compare_digest(authorization.encode(), ("Bearer " + token).encode()):
        raise HTTPException(401, "Unauthorized")


class Submission(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    jobId: str
    ownerId: int
    userId: str
    threadId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    script: str = Field(min_length=1, max_length=90000)
    timeoutSeconds: int = Field(ge=1, le=3600)

    @field_validator("jobId", "userId")
    @classmethod
    def canonical(cls, value):
        if str(UUID(value)) != value:
            raise ValueError("Expected UUID")
        return value


@app.post("/jobs", dependencies=[Depends(authorize)], status_code=202)
def submit(payload: Submission):
    if os.getenv("GIS_ENABLED", "false").lower() != "true":
        raise HTTPException(503, "GIS disabled")
    if not payload.script.strip() or len(payload.script.encode()) > 90000:
        raise HTTPException(400, "Invalid script")
    try:
        return app.state.queue.submit(payload.model_dump())
    except Conflict:
        raise HTTPException(409, "Conflicting request") from None


@app.get("/jobs/{job_id}", dependencies=[Depends(authorize)])
def snapshot(job_id: UUID):
    result = app.state.queue.store.get(str(job_id))
    if not result:
        raise HTTPException(404, "Unknown job")
    return result
