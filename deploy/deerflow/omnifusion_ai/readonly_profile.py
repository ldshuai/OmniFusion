"""0B candidate factory. Select only via a trusted worker after admission.

The model can analyze the text already supplied in the conversation. No lead
agent, tool registry, skill assembly, memory writer or subagent is constructed.
"""
from deerflow.agents.thread_state import get_thread_state_schema, normalize_middleware_state_schemas
from deerflow.models import create_chat_model
from deerflow.models.selection import authorize_selected_model
from deerflow.runtime.checkpoint_mode import INTERNAL_CHECKPOINT_MODE_KEY
from deerflow.runtime.runs.input_control import run_input_control
from langchain.agents import create_agent
from langchain.agents.middleware import AgentMiddleware, hook_config

from .egress_guard import OmniEgressGuardMiddleware


def _control(runtime):
    context = runtime.context
    control = run_input_control(context)
    if (control is None or control.checkpointer is None or control.inputs.store is None
            or not control.inputs.worker_id or not control.inputs.user_id
            or control.inputs.run_id != context.get("run_id")
            or control.thread_id != context.get("thread_id")
            or control.children or control.tasks or context.get("non_interactive")):
        raise PermissionError("Read-only input controller unavailable")
    return control


class ReadOnlyInputMiddleware(AgentMiddleware):
    # RunInputMiddleware declares manage_current_work on delivery. Use the
    # underlying input lifecycle directly, without importing its control tool.
    async def abefore_model(self, state, runtime):
        if (state.get("goal") or state.get("background_tasks")
                or any(d.get("status") == "in_progress" for d in state.get("delegations") or [])):
            raise PermissionError("Read-only analysis requires an independent turn")
        return await _control(runtime).deliver(state)

    async def awrap_model_call(self, request, handler):
        if request.tools or request.tool_choice:
            raise PermissionError("Read-only analysis cannot bind tools")
        await _control(request.runtime).confirm_checkpoint()
        response = await handler(request)
        for message in response.result:
            if (getattr(message, "tool_calls", None) or getattr(message, "invalid_tool_calls", None)
                    or message.additional_kwargs.get("tool_calls") or message.additional_kwargs.get("function_call")):
                raise PermissionError("Read-only analysis cannot invoke tools")
        return response

    @hook_config(can_jump_to=["model"])
    async def aafter_agent(self, state, runtime):
        return await _control(runtime).finish_graph(state, runtime)


def readonly_agent_factory(config, *, app_config):
    configurable = config.get("configurable") or {}
    options = {**configurable, **(config.get("context") or {})}
    if any(options.get(k) for k in ("is_plan_mode", "is_bootstrap", "subagent_enabled",
                                    "is_subagent", "non_interactive")):
        raise PermissionError("Unsupported read-only execution mode")
    name = "omnifusion"
    if any(options.get(k) not in (None, name) for k in ("model_name", "model", "model_selection_requested")):
        raise PermissionError("Unsupported read-only model")
    authorize_selected_model(name, context=options, app_config=app_config)
    if app_config.get_model_config(name).use != "langchain_openai:ChatOpenAI":
        raise PermissionError("Unsupported read-only provider")
    model = create_chat_model(name=name, app_config=app_config, attach_tracing=False)
    for params in (model.model_kwargs, model.extra_body or {}):
        if any(k in params for k in ("tools", "tool_choice", "functions", "function_call")):
            raise PermissionError("Unexpected provider tools")
    mode = configurable.get(INTERNAL_CHECKPOINT_MODE_KEY, app_config.database.checkpoint_channel_mode)
    middleware = [ReadOnlyInputMiddleware(), OmniEgressGuardMiddleware(allowed_tools=[])]
    graph = create_agent(
        model=model,
        tools=[],
        middleware=normalize_middleware_state_schemas(middleware, mode),
        system_prompt="你是只读数据分析助手。仅依据对话文本分析，遵循最新的用户补充。无法访问外部数据或执行操作。",
        state_schema=get_thread_state_schema(mode),
        context_schema=dict,
    )
    if "tools" in graph.nodes:
        raise PermissionError("Unexpected tool executor")
    return graph
