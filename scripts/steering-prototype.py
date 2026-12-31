"""Document 33 0B only. Mount as /probe/probe.py in a disposable Gateway.

No production entry point imports this script. Never point it at a shared home.
"""
import os

if __name__ != "__main__" or os.getenv("OMNI_ISOLATED_STEERING_PROBE") != "1":
    raise SystemExit("Isolated steering probe only")

import prepare

prepare.prepare()
prepare.apply_thread_tool_promotion_patch()
prepare.apply_gis_scope()
prepare.apply_sql_analyst_subagent_tool_groups()

import uvicorn
from fastapi import HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field
from app.gateway import services
from app.gateway.app import app
from app.gateway.run_models import RunCreateRequest
from deerflow.utils.thread_id import ThreadId
from omnifusion_ai import steering_inputs


from deerflow.runtime.runs.worker import RunContext

if "restricted_profile" not in RunContext.__dataclass_fields__:
    raise RuntimeError("Build the isolated image with steering-0b.patch first")


class Analysis(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str = Field(min_length=1, max_length=4096)


@app.post("/api/omni/threads/{thread_id}/analysis", include_in_schema=False)
async def analysis(thread_id: ThreadId, request: Request, body: Analysis):
    if not body.text.strip():
        raise HTTPException(422, "Text required")
    request.state.restricted_run_profile = await steering_inputs.binding(request, thread_id)
    payload = RunCreateRequest(
        assistant_id="lead_agent",
        input={"messages": [{"role": "user", "content": body.text}]},
        context={"model_name": "omnifusion", "subagent_enabled": False},
    )
    record = await services.start_run(payload, thread_id, request, require_existing_thread=True)
    return {"run_id": record.run_id}


steering_inputs.install(app)
uvicorn.run(app, host="0.0.0.0", port=8001)
