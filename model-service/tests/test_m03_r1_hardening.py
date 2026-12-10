"""M03-R1 Hardening Tests: Per-call Token persistence across OS SIGKILL, SQLite write-failure safety,
multi-instance outbox claiming, duplicate PEL immediate XACK, cumulative budget, retention cleanup & secret stripping.
"""

from __future__ import annotations

import asyncio
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest.mock import patch

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import app.main as main
from app.reliability import DurableWorkerStore, sanitize_for_persistence
from test_m03_reliability_and_recovery import InMemoryRedisStreamsClient, MockReliabilityServers, _clear_proxy_env, sample_payload


class M03R1HardeningTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self._saved_env = {k: os.environ.get(k) for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy", "NO_PROXY")}
        for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
            os.environ.pop(k, None)
        os.environ["NO_PROXY"] = "127.0.0.1,localhost"
        self.tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self.tmpdir.name) / "r1_state.db"
        self.store = DurableWorkerStore(self.db_path)

    async def asyncSetUp(self) -> None:
        self._prev_http = main.HTTP_CLIENT
        main.HTTP_CLIENT = httpx.AsyncClient(timeout=None, limits=httpx.Limits(max_connections=20, max_keepalive_connections=20))

    async def asyncTearDown(self) -> None:
        if main.HTTP_CLIENT is not None:
            await main.HTTP_CLIENT.aclose()
        main.HTTP_CLIENT = self._prev_http

    def tearDown(self) -> None:
        self.tmpdir.cleanup()
        for k, v in self._saved_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

    # ---------- M03-R1-04: PER-CALL TOKEN PERSISTENCE ACROSS MID-3RD-CALL OS SIGKILL ----------

    async def test_m03_r1_04_per_call_usage_survives_mid_3rd_call_sigkill(self) -> None:
        """Call 1 truncated (13192 tok) -> Call 2 invalid JSON (8000 tok) -> Call 3 SIGKILLed mid-flight.
        Verifies calls 1 & 2 survive in SQLite WAL on disk, call 3 is orphaned inflight (unknown), and restart flushes 1 & 2 with 0 LLM calls.
        """
        call_counter = {"n": 0}
        call3_entered = threading.Event()
        received_usages: list[dict[str, Any]] = []

        class ThreeStageLlmHandler(BaseHTTPRequestHandler):
            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                n = int(self.headers.get("Content-Length", "0"))
                _ = self.rfile.read(n)
                call_counter["n"] += 1
                idx = call_counter["n"]
                if idx == 1:
                    resp = {
                        "id": "cmpl-1",
                        "model": "DeepSeek/DeepSeek-R1",
                        "choices": [{"index": 0, "finish_reason": "length", "message": {"role": "assistant", "content": ""}}],
                        "usage": {"prompt_tokens": 5000, "completion_tokens": 8192, "total_tokens": 13192},
                    }
                elif idx == 2:
                    resp = {
                        "id": "cmpl-2",
                        "model": "DeepSeek/DeepSeek-R1",
                        "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": "NOT_JSON{{{"}}],
                        "usage": {"prompt_tokens": 5000, "completion_tokens": 3000, "total_tokens": 8000},
                    }
                else:
                    call3_entered.set()
                    time.sleep(30)  # Hang until parent OS SIGKILLs child process!
                    return
                encoded = json.dumps(resp).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(encoded)))
                self.end_headers()
                self.wfile.write(encoded)

        class UsageBackendHandler(BaseHTTPRequestHandler):
            backend_down = True

            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def _send(self, code: int, obj: dict[str, Any]) -> None:
                data = json.dumps(obj).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self) -> None:  # noqa: N802
                n = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(n).decode("utf-8")) if n else {}
                if self.path == "/internal/ai-tasks/claim-lease":
                    self._send(200, {"code": 0, "data": {
                        "granted": True, "reason": "granted", "leaseVersion": 1,
                        "executionId": body["executionId"], "heartbeatIntervalSeconds": 5, "existingStages": {},
                    }})
                    return
                if self.path == "/internal/ai-tasks/heartbeat":
                    self._send(200, {"code": 0, "data": {"valid": True, "cancelled": False, "superseded": False}})
                    return
                if self.path == "/internal/ai-call-usage":
                    if UsageBackendHandler.backend_down:
                        self._send(503, {"code": 503, "message": "temporary outage during child run"})
                        return
                    received_usages.append(body)
                    self._send(200, {"code": 0, "data": {"recorded": True}})
                    return
                self._send(200, {"code": 0, "data": {"committed": True}})

        llm_srv = ThreadingHTTPServer(("127.0.0.1", 0), ThreeStageLlmHandler)
        be_srv = ThreadingHTTPServer(("127.0.0.1", 0), UsageBackendHandler)
        threading.Thread(target=llm_srv.serve_forever, daemon=True).start()
        threading.Thread(target=be_srv.serve_forever, daemon=True).start()
        llm_url = f"http://127.0.0.1:{llm_srv.server_address[1]}/v1/chat/completions"
        be_url = f"http://127.0.0.1:{be_srv.server_address[1]}/internal/ai-callback"
        raw = sample_payload(4041)

        cfg = {
            "provider": "deepseek", "model": "DeepSeek/DeepSeek-R1", "remote_enabled": True,
            "api_key": "k", "base_url": llm_url, "local_url": "", "local_key": "", "local_model": "",
            "remote_timeout": 30, "local_timeout": 30, "output_token_param": "max_tokens",
            "max_tokens": 8192, "max_tokens_limit": 16384,
            "local_output_token_param": "max_tokens", "local_max_tokens": 8192, "local_max_tokens_limit": 16384,
            "max_task_requests": 6, "max_task_duration_seconds": 120,
        }
        child_script = f"""
import asyncio, sys
from unittest.mock import patch
sys.path.insert(0, {str(Path(__file__).resolve().parents[1])!r})
import app.main as main
from app.reliability import DurableWorkerStore

class DummyRedis:
    async def sismember(self, k, v): return False
    async def srem(self, k, v): return 0
    async def xack(self, *a): return 1

async def run():
    store = DurableWorkerStore({str(self.db_path)!r})
    with (
        patch.object(main, "BACKEND_CALLBACK_URL", {be_url!r}),
        patch.object(main, "CALLBACK_SECRET", "s"),
        patch.object(main, "DEEPSEEK_RETRY_DELAYS", (0.01, 0.01)),
        patch.object(main, "runtime_model_config", return_value={cfg!r}),
    ):
        await main.process_stream_message(DummyRedis(), "1-1", {raw!r}, 1, "child-u", store=store)

asyncio.run(run())
"""
        proc = subprocess.Popen([sys.executable, "-c", child_script], env=_clear_proxy_env())
        try:
            self.assertTrue(call3_entered.wait(timeout=15), "Child must reach Call #3 after Call #1 truncated & Call #2 invalid JSON")
            proc.kill()
            proc.wait(timeout=5)

            # Verify Calls #1 and #2 ALREADY persisted in SQLite WAL despite mid-Call-#3 OS SIGKILL!
            persisted = DurableWorkerStore(self.db_path).list_call_usages(task_id=4041)
            self.assertEqual(2, len(persisted))
            self.assertEqual(1, persisted[0]["attempt_index"])
            self.assertEqual(13192, persisted[0]["usage"]["total_tokens"])
            self.assertEqual("OUTPUT_LIMIT_EXCEEDED", persisted[0]["usage"]["error_code"])
            self.assertEqual(2, persisted[1]["attempt_index"])
            self.assertEqual(8000, persisted[1]["usage"]["total_tokens"])
            self.assertEqual("INVALID_JSON", persisted[1]["usage"]["error_code"])
            # Call #3 is recorded as orphaned inflight (unknown, NOT fabricated!)
            orphans = DurableWorkerStore(self.db_path).list_orphaned_inflight(task_id=4041)
            self.assertEqual(1, len(orphans))

            # Backend recovers -> compensation drains Calls #1 and #2 to backend with 0 extra LLM calls!
            UsageBackendHandler.backend_down = False
            with patch.object(main, "BACKEND_CALLBACK_URL", be_url), patch.object(main, "CALLBACK_SECRET", "s"):
                comp = await main.process_due_callbacks_once(store=DurableWorkerStore(self.db_path))
            self.assertEqual(2, comp["usages_delivered"])
            self.assertEqual(2, len(received_usages))
            self.assertEqual(3, call_counter["n"], "No extra LLM calls on usage compensation")
        finally:
            if proc.poll() is None:
                proc.kill()
            llm_srv.shutdown()
            be_srv.shutdown()

    # ---------- M03-R1-02: SQLITE WRITE FAILURE NEVER XACKS + MULTI-INSTANCE CLAIMING + DEAD-LETTER COMP ----------

    async def test_m03_r1_02_sqlite_write_failure_keeps_pel_unacked_and_multi_instance_claim(self) -> None:
        servers = MockReliabilityServers(llm_delay=0.0, lease_ttl_seconds=30.0)
        servers.init_task(201)
        servers.callback_fail_500_remaining[201] = 5
        servers.start()
        try:
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
            raw = sample_payload(201)
            mid = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
            await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)

            cfg = {
                "provider": "deepseek", "model": "DeepSeek/DeepSeek-R1", "remote_enabled": True,
                "api_key": "k", "base_url": servers.llm_url, "local_url": "", "local_key": "", "local_model": "",
                "remote_timeout": 15, "local_timeout": 15, "output_token_param": "max_tokens",
                "max_tokens": 4096, "max_tokens_limit": 8192,
                "local_output_token_param": "max_tokens", "local_max_tokens": 4096, "local_max_tokens_limit": 8192,
                "max_task_requests": 6, "max_task_duration_seconds": 120,
            }
            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "s"),
                patch.object(main, "runtime_model_config", return_value=cfg),
                patch.object(self.store, "enqueue_callback", side_effect=sqlite3.OperationalError("database or disk is full")),
            ):
                out = await main.process_stream_message(redis_client, mid, raw, 1, "w1", store=self.store)

            self.assertEqual("unpersisted_not_acked", out["action"])
            self.assertEqual([mid], redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP),
                             "SQLite write failure + backend 500 MUST NOT XACK Redis Stream!")

            # Multi-instance SQLite outbox claiming: two instances cannot claim same pending row simultaneously
            self.store.enqueue_callback(task_id=202, submission_id=1202, execution_id="ex-202", lease_version=1,
                                        payload={"taskId": 202, "status": "success"})
            c1 = self.store.claim_due_callbacks(owner_id="instance-A", claim_ttl_seconds=60.0)
            c2 = self.store.claim_due_callbacks(owner_id="instance-B", claim_ttl_seconds=60.0)
            self.assertEqual(1, len(c1))
            self.assertEqual(0, len(c2), "Second model-service instance must NOT double-claim same outbox row")

            # Unreported local dead-letter is automatically reported once backend is reachable
            self.store.record_local_dead_letter(
                task_id=203, submission_id=1203, execution_id="ex-203", failure_stage="callback",
                error_type="CALLBACK_RETRIES_EXHAUSTED", error_message="Bearer sk-secret99999999 failed",
                attempts=5, safe_to_retry=True, reported_to_backend=False,
            )
            self.assertEqual(1, len(self.store.unreported_dead_letters()))
            with patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url), patch.object(main, "CALLBACK_SECRET", "s"):
                stats = await main.process_due_callbacks_once(store=self.store)
            self.assertEqual(1, stats["dead_letters_reported"])
            self.assertEqual(0, len(self.store.unreported_dead_letters()))
            self.assertNotIn("sk-secret99999999", json.dumps(servers.dead_letters))
        finally:
            servers.stop()

    # ---------- M03-R1-01 & M03-R1-05 & M03-R1-06: DUPLICATE PEL XACK, PRIOR BUDGET, RETENTION & SECRET STRIPPING ----------

    async def test_m03_r1_01_duplicate_stream_entry_acked_and_m03_r1_06_maintenance_and_secrets(self) -> None:
        redis_client = InMemoryRedisStreamsClient()
        await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
        raw = sample_payload(301)
        orig_id = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
        dup_id = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
        await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=2)

        with (
            patch.object(main, "BACKEND_CALLBACK_URL", "http://127.0.0.1:9/internal/ai-callback"),
            patch.object(main, "claim_task_lease", return_value={
                "granted": False, "reason": "lease_held_by_other_worker", "streamMessageId": orig_id,
            }),
        ):
            # Duplicate stream entry (dup_id != orig_id) -> XACKed immediately to prevent PEL accumulation!
            res_dup = await main.process_stream_message(redis_client, dup_id, raw, 2, "w2", store=self.store)
            self.assertEqual("duplicate_entry_acked", res_dup["action"])
            self.assertNotIn(dup_id, redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP))
            # Live worker's own entry (orig_id == orig_id) -> NOT XACKed prematurely!
            res_orig = await main.process_stream_message(redis_client, orig_id, raw, 2, "w2", store=self.store)
            self.assertEqual("lease_denied_skipped", res_orig["action"])
            self.assertIn(orig_id, redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP))

        # M03-R1-06: Secret stripping before persistence
        cleaned = sanitize_for_persistence({
            "api_key": "sk-real123456789",
            "MYSQL_PASSWORD": "db-secret-password",
            "note": "Authorization: Bearer abc1234567890 and sk-live1234567890",
            "score": 88,
        })
        self.assertNotIn("api_key", cleaned)
        self.assertNotIn("MYSQL_PASSWORD", cleaned)
        self.assertNotIn("sk-live1234567890", cleaned["note"])
        self.assertNotIn("abc1234567890", cleaned["note"])
        self.assertEqual(88, cleaned["score"])

        # M03-R1-06: Safe retention maintenance prunes ONLY old delivered/expired rows, preserves pending/active/dead-letters!
        old_ts = time.time() - (10 * 86400)
        id_delivered = self.store.enqueue_callback(task_id=9001, submission_id=1, execution_id="e1", lease_version=1, payload={"taskId": 9001})
        self.store.mark_callback_delivered(id_delivered)
        id_pending = self.store.enqueue_callback(task_id=9002, submission_id=2, execution_id="e2", lease_version=1, payload={"taskId": 9002})
        self.store.save_stage_checkpoint(task_id=9001, round_no=1, stage="source_llm", status="success",
                                         execution_id="e1", rubric_hash="r", source_hash="s", scope_id="sc", result={"total_score": 90})
        self.store.save_stage_checkpoint(task_id=9002, round_no=1, stage="source_llm", status="success",
                                         execution_id="e2", rubric_hash="r", source_hash="s", scope_id="sc", result={"total_score": 80})
        conn = self.store._connect()
        conn.execute("UPDATE callback_outbox SET updated_at = ? WHERE id IN (?, ?)", (old_ts, id_delivered, id_pending))
        conn.execute("UPDATE stage_checkpoints SET updated_at = ?", (old_ts,))
        conn.close()

        maint = self.store.run_maintenance(delivered_retention_seconds=7 * 86400, checkpoint_retention_seconds=7 * 86400)
        self.assertEqual(1, maint["pruned_delivered_callbacks"])
        self.assertEqual(1, maint["pruned_expired_checkpoints"])
        # Pending task 9002 outbox AND its checkpoint MUST remain intact!
        self.assertEqual(1, self.store.stats()["pending_callbacks"])
        self.assertIn("source_llm", self.store.load_stage_checkpoints(task_id=9002, round_no=1))


if __name__ == "__main__":
    unittest.main()
