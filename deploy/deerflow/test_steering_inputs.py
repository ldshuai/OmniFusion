"""Run inside the isolated Gateway image. Uses a disposable SQLite repository."""
import asyncio
import hashlib
from importlib.util import find_spec
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

if find_spec("deerflow") is None:
    raise unittest.SkipTest("Run in the isolated DeerFlow image")

from fastapi import FastAPI
from sqlalchemy import update
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine
from deerflow.persistence.run.model import RunRow
from deerflow.runtime.runs.input_control import RunInputControl
from omnifusion_ai import steering_inputs as api


class Inputs(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = FastAPI()
        api.install(self.app)
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        db = create_async_engine("sqlite+aiosqlite:///" + folder.name + "/probe.db")
        self.addAsyncCleanup(db.dispose)
        async with db.begin() as conn:
            await conn.run_sync(RunRow.__table__.create)
        self.session = async_sessionmaker(db, expire_on_commit=False)
        async with self.session.begin() as session:
            session.add(RunRow(run_id="r", thread_id="t", user_id="u", status="running",
                               producer_epoch="e1", producer_state="open", owner_worker_id="w"))
        self.account = SimpleNamespace(disabled=False, needs_setup=False, token_version=1)
        self.enterContext(patch.object(api, "get_local_provider", return_value=SimpleNamespace(
            get_user=AsyncMock(return_value=self.account))))
        self.store = api.RunRepository(self.session)
        self.app.state.run_manager = SimpleNamespace(input_store=self.store)
        self.app.state.thread_store = SimpleNamespace(get=AsyncMock(return_value={"user_id":"u", "incarnation":"original"}))
        self.app.state.checkpointer = object()
        self.grant = api._Binding("u", "actor", "t", "original", 1, api.weakref.ref(self.app))
        self.saver = SimpleNamespace(aget_tuple=AsyncMock())
        native = api.RunInputs(self.store, "r", "u", "w")
        scoped = self.grant.bind_inputs(native, "t", "original", self.saver)
        self.control = RunInputControl(scoped, agent_runs=None, thread_id="t", checkpointer=self.saver)
        self.inputs = self.control.inputs
        await self.inputs.reopen()
        self.client = api._ScopedInputs(self.store, "r", self.grant, expires=time.time()+20)

    async def test_early_withdraw(self):
        digest = hashlib.sha256(b"abc").hexdigest()
        with self.assertRaises(api.InputConflict):
            await self.client.withdraw("k")
        first = await self.client.withdraw("k", digest)
        self.assertEqual(first, await self.client.withdraw("k", digest))
        with self.assertRaises(api.InputConflict):
            await self.client.accept("k", "abc")
        self.assertIsNone(await self.control.deliver({}))

    async def test_withdraw_post_race(self):
        for i in range(4):
            key = f"k{i}"
            _, result = await asyncio.gather(self.client.accept(key, "abc"),
                                             self.client.withdraw(key, hashlib.sha256(b"abc").hexdigest()),
                                             return_exceptions=True)
            self.assertEqual(api._find(result, key)["status"], "cancelled")
        self.assertIsNone(await self.control.deliver({}))

    async def test_grant_and_native_boundary(self):
        native = api.RunInputs(self.store, "r", "u")
        with self.assertRaises(api.InputConflict):
            await native.submit("key", "content", "queue")
        for field in ("actor", "incarnation", "thread_id", "version"):
            prior = dict(**self.grant.frozen(), app_ref=self.grant.app_ref)
            prior[field] = "another"
            foreign = api._ScopedInputs(self.store, "r", api._Binding(**prior), expires=time.time()+10)
            with self.assertRaises(api.InputConflict):
                await foreign.accept("key", "content")

    async def test_pause_and_evidence(self):
        await self.client.accept("z", "first")
        await self.client.accept("z", "first")
        with self.assertRaises(api.InputConflict):
            await self.client.accept("z", "changed")
        await self.client.accept("a", "second")
        delta = await self.control.deliver({})
        self.assertEqual([m.content for m in delta["messages"]], ["first", "second"])
        with self.assertRaises(api.InputConflict):
            await self.inputs.claim_steer(["z"])
        await self.inputs.pause()
        with self.assertRaises(api.InputConflict):
            await self.inputs.reopen()
        with self.assertRaises(api.InputConflict):
            await self.client.withdraw("z")
        progress_only = {"applied_run_inputs": delta["applied_run_inputs"]}
        self.saver.aget_tuple.return_value = SimpleNamespace(checkpoint={"id": "p0", "channel_values": progress_only})
        await self.inputs.acknowledge(["z"])
        self.assertEqual((await self.inputs.read())["items"][0]["status"], "applying")
        self.saver.aget_tuple.return_value = SimpleNamespace(checkpoint={"id": "p1", "channel_values": delta})
        await self.control.confirm_checkpoint()
        state = await self.inputs.read()
        self.assertEqual([(i["application_seq"], i["status"], i["checkpoint_id"]) for i in state["items"]],
                         [(1, "applied", "p1"), (2, "applied", "p1")])

    async def test_revoke_before_finish(self):
        await self.client.accept("k", "secret")
        self.account.token_version += 1
        self.assertIsNone(await self.control.finish_graph({}, SimpleNamespace(context={})))
        self.assertEqual((await self.inputs.read())["items"][0]["status"], "not_applied")

    async def test_capability_loss(self):
        await self.client.accept("k", "private")
        self.app.state.omni_steering_paused = True
        self.assertEqual(await self.inputs.claim_steer(["k"]), [])
        self.assertEqual((await self.inputs.read())["items"][0]["status"], "not_applied")
        self.assertEqual((await self.client.withdraw("k"))["items"][0]["status"], "cancelled")

    async def test_missing_dependency(self):
        self.app.state.checkpointer = None
        self.assertFalse(self.inputs._available())
        self.app.state.checkpointer = object()
        self.app.state.run_manager.input_store = None
        self.assertFalse(self.inputs._available())
        self.app.state.run_manager.input_store = self.store
        self.app.router.routes[:] = [r for r in self.app.router.routes if getattr(r, "endpoint", None) is not api._action]
        self.assertFalse(self.inputs._available())

    async def test_stale_worker(self):
        await self.client.accept("k", "abc")
        async with self.session.begin() as session:
            await session.execute(update(RunRow).values(producer_epoch="e2", producer_state="revoked"))
        with self.assertRaises(api.InputConflict):
            await self.inputs.claim_steer(["k"])
        with self.assertRaises(api.InputConflict):
            await self.client.accept("k2", "abc")

    async def test_recovery(self):
        await self.client.accept("k", "abc")
        delta = await self.control.deliver({})
        async with self.session.begin() as session:
            await session.execute(update(RunRow).values(status="error", producer_epoch="e2", producer_state="revoked"))
        async def history(config, limit):
            yield SimpleNamespace(checkpoint={"id": "p1", "channel_values": delta})
        self.client.checkpointer = SimpleNamespace(alist=history)
        item = (await self.inputs.read())["items"][0]
        await self.client.reconcile(item)
        first = await self.inputs.read()
        self.assertEqual(first["items"][0]["status"], "applied")
        await self.client.reconcile(item)
        self.assertEqual(first, await self.inputs.read())


if __name__ == "__main__":
    unittest.main()
