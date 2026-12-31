"""Isolated DeerFlow image tests. No model credentials or network needed."""
from importlib.util import find_spec
import unittest
from types import SimpleNamespace
from unittest.mock import patch

if find_spec("deerflow") is None:
    raise unittest.SkipTest("Run in the isolated DeerFlow image")

from langchain_core.callbacks import AsyncCallbackHandler
from deerflow.runtime.runs.input_control import RunInputControl
from deerflow.runtime.runs.inputs import INPUT_CONTEXT_KEY, RunInputs, empty_input_state
from langchain_core.language_models.fake_chat_models import FakeMessagesListChatModel
from langchain_core.messages import AIMessage, HumanMessage
from langgraph.checkpoint.memory import InMemorySaver
from omnifusion_ai import readonly_profile as profile


class Model(FakeMessagesListChatModel):
    model_kwargs: dict = {}
    extra_body: dict = {}

    def bind_tools(self, *args, **kwargs):
        raise AssertionError("Tool binding reached the provider")


class Store:
    def __init__(self):
        self.state = empty_input_state()

    async def get(self, *args, **kwargs):
        return {"run_inputs": self.state}

    async def mutate_run_inputs(self, run_id, change, **kwargs):
        change(self.state, {"status": "running"})
        return self.state


class ProfileTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.store = Store()
        self.inputs = RunInputs(self.store, "r", "u", "w")
        self.checkpointer = InMemorySaver()
        self.control = RunInputControl(self.inputs, agent_runs=object(), thread_id="t", checkpointer=self.checkpointer)
        self.context = {"run_id": "r", "thread_id": "t", INPUT_CONTEXT_KEY: self.control}
        self.app = SimpleNamespace(database=SimpleNamespace(checkpoint_channel_mode="full"),
                                   authorization=None,
                                   get_model_config=lambda _: SimpleNamespace(use="langchain_openai:ChatOpenAI"))

    async def execute(self, message, callbacks=None, **options):
        model = Model(responses=[message])
        config = {"callbacks": callbacks or [], "configurable": {"thread_id": "t", **options}}
        with patch.object(profile, "create_chat_model", return_value=model):
            graph = profile.readonly_agent_factory(config, app_config=self.app)
        self.assertNotIn("tools", graph.nodes)
        graph.checkpointer = self.checkpointer
        return await graph.ainvoke({"messages": [HumanMessage("分析文本")]}, config=config, context=self.context)

    async def test_steer(self):
        await self.inputs.submit("q", "请改为中文", "steer")
        state = await self.execute(AIMessage("好的"))
        self.assertEqual(state["messages"][-2].additional_kwargs["run_input_id"], "q")
        self.assertEqual(self.store.state["items"][0]["status"], "applied")
        self.assertTrue(self.store.state["closed"])

    async def test_steer_during_model(self):
        inputs = self.inputs
        calls = []

        class DuringInference(AsyncCallbackHandler):
            async def on_chat_model_start(self, serialized, messages, **kwargs):
                calls.append(messages[0][-1].content)
                if len(calls) == 1:
                    await inputs.submit("q", "请改为中文", "steer")

        await self.execute(AIMessage("收到"), callbacks=[DuringInference()])
        self.assertEqual(calls, ["分析文本", "请改为中文"])
        self.assertEqual(self.store.state["items"][0]["status"], "applied")

    async def test_no_control(self):
        self.context.pop(INPUT_CONTEXT_KEY)
        with self.assertRaises(PermissionError):
            await self.execute(AIMessage("no"))

    async def test_modes(self):
        for key in ("subagent_enabled", "is_plan_mode", "is_subagent", "non_interactive", "model_name"):
            with self.assertRaises(PermissionError):
                await self.execute(AIMessage("no"), **{key: True})

    async def test_injected_tool_call(self):
        await self.inputs.submit("q", "停止当前工作", "steer")
        with self.assertRaisesRegex(PermissionError, "invoke tools"):
            await self.execute(AIMessage("", tool_calls=[dict(name="manage_current_work", args={"action": "stop"}, id="1")]))


if __name__ == "__main__":
    unittest.main()
