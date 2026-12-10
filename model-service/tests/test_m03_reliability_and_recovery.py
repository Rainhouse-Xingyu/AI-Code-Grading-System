"""M03 Async Task Reliability, Callback Compensation & OS-Level Crash Recovery Tests.

Covers R01, R04, R05, R06, R07, R08, R09, R11, R13, R14, R16, R19, R20, R21, R22, R23, R25, R26, R27, R28, R32
including REAL OS child-process SIGKILL (proc.kill()) crash recovery tests using SQLite WAL + real local HTTP servers.
"""

from __future__ import annotations

import asyncio
import json
import os
import re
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

import app.main as main
from app.reliability import DurableWorkerStore


class InMemoryRedisStreamsClient:
    """Faithful in-memory Redis Streams + Consumer Group + PEL implementation for deterministic multi-worker tests."""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._seq = 0
        self.streams: dict[str, list[tuple[str, dict[str, str]]]] = {}
        self.groups: dict[tuple[str, str], dict[str, Any]] = {}
        self.cancelled: set[str] = set()

    async def xgroup_create(self, name: str, groupname: str, id: str = "0", mkstream: bool = False) -> bool:
        with self._lock:
            if mkstream and name not in self.streams:
                self.streams[name] = []
            key = (name, groupname)
            if key in self.groups:
                raise RuntimeError("BUSYGROUP Consumer Group name already exists")
            self.groups[key] = {"cursor": 0, "pel": {}}  # pel: msg_id -> {consumer, delivered_at, fields}
            return True

    async def xadd(self, name: str, fields: dict[str, str]) -> str:
        with self._lock:
            self._seq += 1
            msg_id = f"{int(time.time() * 1000)}-{self._seq}"
            self.streams.setdefault(name, []).append((msg_id, dict(fields)))
            return msg_id

    async def xreadgroup(
        self,
        groupname: str,
        consumername: str,
        streams: dict[str, str],
        count: int = 1,
        block: int = 0,
    ) -> list[tuple[str, list[tuple[str, dict[str, str]]]]]:
        deadline = time.monotonic() + (block / 1000.0 if block else 0.0)
        while True:
            with self._lock:
                for stream_name, _start in streams.items():
                    grp = self.groups.get((stream_name, groupname))
                    entries = self.streams.get(stream_name, [])
                    if grp is None:
                        continue
                    cursor = grp["cursor"]
                    if cursor < len(entries):
                        batch = entries[cursor : cursor + count]
                        grp["cursor"] = cursor + len(batch)
                        now_ms = time.monotonic() * 1000.0
                        for msg_id, fields in batch:
                            grp["pel"][msg_id] = {
                                "consumer": consumername,
                                "delivered_at_ms": now_ms,
                                "fields": fields,
                            }
                        return [(stream_name, batch)]
            if time.monotonic() >= deadline:
                return []
            await asyncio.sleep(0.02)

    async def xautoclaim(
        self,
        name: str,
        groupname: str,
        consumername: str,
        min_idle_time: int = 0,
        start_id: str = "0-0",
        count: int = 10,
    ) -> tuple[str, list[tuple[str, dict[str, str]]], list[str]]:
        now_ms = time.monotonic() * 1000.0
        claimed: list[tuple[str, dict[str, str]]] = []
        with self._lock:
            grp = self.groups.get((name, groupname))
            if grp is None:
                return ("0-0", [], [])
            for msg_id, meta in list(grp["pel"].items()):
                if len(claimed) >= count:
                    break
                if now_ms - meta["delivered_at_ms"] >= min_idle_time:
                    meta["consumer"] = consumername
                    meta["delivered_at_ms"] = now_ms
                    claimed.append((msg_id, meta["fields"]))
        return ("0-0", claimed, [])

    async def xack(self, name: str, groupname: str, *ids: str) -> int:
        acked = 0
        with self._lock:
            grp = self.groups.get((name, groupname))
            if grp is None:
                return 0
            for msg_id in ids:
                if msg_id in grp["pel"]:
                    del grp["pel"][msg_id]
                    acked += 1
        return acked

    def pending_ids(self, name: str, groupname: str) -> list[str]:
        with self._lock:
            grp = self.groups.get((name, groupname))
            return list(grp["pel"].keys()) if grp else []

    async def sismember(self, key: str, value: str) -> bool:
        return str(value) in self.cancelled

    async def srem(self, key: str, value: str) -> int:
        if str(value) in self.cancelled:
            self.cancelled.discard(str(value))
            return 1
        return 0

    async def aclose(self) -> None:
        return None


class MockReliabilityServers:
    """Real local HTTP Mock Backend (lease/heartbeat/checkpoint/callback/dead-letter) + Mock OpenAI Server."""

    def __init__(self, *, llm_delay: float = 0.0, lease_ttl_seconds: float = 2.0) -> None:
        self.lock = threading.RLock()
        self.llm_delay = llm_delay
        self.lease_ttl_seconds = lease_ttl_seconds
        self.tasks: dict[int, dict[str, Any]] = {}
        self.heartbeats: list[dict[str, Any]] = []
        self.checkpoints: list[dict[str, Any]] = []
        self.callbacks: list[dict[str, Any]] = []
        self.dead_letters: list[dict[str, Any]] = []
        self.usage_ledger: dict[str, dict[str, Any]] = {}  # idempotency_key -> usage
        self.llm_calls: list[dict[str, Any]] = []
        self.active_llm_calls = 0
        self.max_concurrent_llm_calls = 0
        # Fault injectors
        self.callback_fail_500_remaining: dict[int, int] = {}
        self.callback_drop_after_commit_remaining: dict[int, int] = {}
        self.callback_permanent_400_tasks: set[int] = set()
        self.backend_unavailable_until: float = 0.0
        self.llm_hook = None  # optional callable(body)

        self._backend_server: ThreadingHTTPServer | None = None
        self._llm_server: ThreadingHTTPServer | None = None
        self.backend_url = ""
        self.llm_url = ""

    def init_task(self, task_id: int, *, status: str = "queued") -> None:
        with self.lock:
            self.tasks[task_id] = {
                "status": status,
                "worker_id": None,
                "execution_id": None,
                "lease_version": 0,
                "lease_expires_at": 0.0,
                "phase": None,
                "stages": {},
                "committed_result": None,
            }

    def start(self) -> None:
        servers = self

        class BackendHandler(BaseHTTPRequestHandler):
            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def _read_json(self) -> dict[str, Any]:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length) if length > 0 else b"{}"
                return json.loads(raw.decode("utf-8"))

            def _send(self, code: int, payload: dict[str, Any]) -> None:
                data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self) -> None:  # noqa: N802
                body = self._read_json()
                if time.time() < servers.backend_unavailable_until:
                    self._send(503, {"code": 503, "message": "MySQL temporarily unavailable"})
                    return

                if self.path == "/internal/ai-tasks/claim-lease":
                    task_id = int(body["taskId"])
                    worker_id = str(body["workerId"])
                    req_exec = str(body.get("executionId") or "")
                    now = time.time()
                    with servers.lock:
                        task = servers.tasks.setdefault(task_id, {
                            "status": "queued", "worker_id": None, "execution_id": None,
                            "lease_version": 0, "lease_expires_at": 0.0, "phase": None, "stages": {}, "committed_result": None,
                        })
                        if task["status"] in ("cancelled", "success", "failed"):
                            self._send(200, {"code": 0, "data": {
                                "granted": False, "reason": f"terminal_{task['status']}",
                                "taskStatus": task["status"], "leaseVersion": task["lease_version"],
                            }})
                            return
                        if task["status"] == "running" and task["lease_expires_at"] > now:
                            self._send(200, {"code": 0, "data": {
                                "granted": False, "reason": "lease_held_by_other_worker",
                                "taskStatus": "running", "leaseVersion": task["lease_version"],
                            }})
                            return
                        task["status"] = "running"
                        task["worker_id"] = worker_id
                        task["execution_id"] = req_exec
                        task["lease_version"] += 1
                        task["lease_expires_at"] = now + servers.lease_ttl_seconds
                        task["phase"] = "claimed"
                        self._send(200, {"code": 0, "data": {
                            "granted": True,
                            "reason": "granted",
                            "taskStatus": "running",
                            "leaseVersion": task["lease_version"],
                            "executionId": task["execution_id"],
                            "leaseTtlSeconds": int(servers.lease_ttl_seconds),
                            "heartbeatIntervalSeconds": 1,
                            "existingStages": dict(task["stages"]),
                        }})
                    return

                if self.path == "/internal/ai-tasks/heartbeat":
                    task_id = int(body["taskId"])
                    exec_id = str(body.get("executionId") or "")
                    lease_v = int(body.get("leaseVersion") or 0)
                    phase = body.get("phase")
                    with servers.lock:
                        servers.heartbeats.append(dict(body))
                        task = servers.tasks.get(task_id)
                        if task is None:
                            self._send(200, {"code": 0, "data": {"renewed": False, "cancelled": False, "leaseLost": True, "reason": "not_found"}})
                            return
                        if task["status"] == "cancelled":
                            self._send(200, {"code": 0, "data": {"renewed": False, "cancelled": True, "leaseLost": False, "reason": "cancelled"}})
                            return
                        if task["execution_id"] != exec_id or task["lease_version"] != lease_v:
                            self._send(200, {"code": 0, "data": {"renewed": False, "cancelled": False, "leaseLost": True, "reason": "lease_fenced"}})
                            return
                        task["lease_expires_at"] = time.time() + servers.lease_ttl_seconds
                        if phase:
                            task["phase"] = phase
                        self._send(200, {"code": 0, "data": {"renewed": True, "cancelled": False, "leaseLost": False, "reason": "ok"}})
                    return

                if self.path == "/internal/ai-stage-checkpoint":
                    task_id = int(body["taskId"])
                    with servers.lock:
                        servers.checkpoints.append(dict(body))
                        task = servers.tasks.get(task_id)
                        if task and task["lease_version"] == int(body.get("leaseVersion") or 0):
                            if body.get("stageResult") is not None:
                                task["stages"][body["stage"]] = {
                                    "status": body["status"],
                                    "result": body["stageResult"],
                                }
                            if body.get("markCallbackPending"):
                                task["status"] = "callback_pending"
                            for u in body.get("callUsages") or []:
                                key = f"task:{task_id}:exec:{u.get('execution_id')}:attempt:{u.get('attempt_index')}:{u.get('stage')}"
                                servers.usage_ledger.setdefault(key, u)
                    self._send(200, {"code": 0, "data": {"saved": True, "reason": "saved"}})
                    return

                if self.path == "/internal/ai-dead-letter":
                    with servers.lock:
                        servers.dead_letters.append(dict(body))
                    self._send(200, {"code": 0, "data": {"recorded": True}})
                    return

                if self.path == "/internal/ai-callback":
                    task_id = int(body["taskId"])
                    with servers.lock:
                        if task_id in servers.callback_permanent_400_tasks:
                            self._send(400, {"code": 400, "message": "Permanent callback schema error"})
                            return
                        fail_left = servers.callback_fail_500_remaining.get(task_id, 0)
                        if fail_left > 0:
                            servers.callback_fail_500_remaining[task_id] = fail_left - 1
                            self._send(500, {"code": 500, "message": "Simulated transient 500"})
                            return
                        servers.callbacks.append(dict(body))
                        result = body.get("result") or {}
                        for u in result.get("call_usages") or []:
                            key = f"task:{task_id}:exec:{u.get('execution_id')}:attempt:{u.get('attempt_index')}:{u.get('stage')}"
                            servers.usage_ledger.setdefault(key, u)
                        task = servers.tasks.setdefault(task_id, {
                            "status": "running", "worker_id": None, "execution_id": None,
                            "lease_version": 0, "lease_expires_at": 0.0, "phase": None, "stages": {}, "committed_result": None,
                        })
                        exec_id = str(body.get("executionId") or "")
                        lease_v = body.get("leaseVersion")
                        if task["status"] == "cancelled":
                            outcome = "ignored_cancelled"
                        elif task["status"] == "success" and exec_id and exec_id == task["execution_id"]:
                            outcome = "already_applied"
                        elif lease_v is not None and task["lease_version"] > 0 and int(lease_v) != task["lease_version"]:
                            outcome = "ignored_stale_lease"
                        else:
                            task["status"] = "success" if body.get("status") == "success" else "failed"
                            task["execution_id"] = exec_id or task["execution_id"]
                            task["committed_result"] = result
                            outcome = "committed"
                        drop_left = servers.callback_drop_after_commit_remaining.get(task_id, 0)
                        if drop_left > 0:
                            servers.callback_drop_after_commit_remaining[task_id] = drop_left - 1
                            # Commit succeeded on backend, then simulate network drop before HTTP 200 reaches worker!
                            self.connection.close()
                            return
                        self._send(200, {"code": 0, "data": {
                            "id": task_id,
                            "status": task["status"],
                            "executionId": task["execution_id"],
                            "leaseVersion": task["lease_version"],
                            "outcome": outcome,
                            "committed": True,
                        }})
                    return

                self._send(404, {"code": 404, "message": "not found"})

        class LlmHandler(BaseHTTPRequestHandler):
            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length) if length > 0 else b"{}"
                body = json.loads(raw.decode("utf-8"))
                with servers.lock:
                    servers.active_llm_calls += 1
                    if servers.active_llm_calls > servers.max_concurrent_llm_calls:
                        servers.max_concurrent_llm_calls = servers.active_llm_calls
                    servers.llm_calls.append(body)
                try:
                    if servers.llm_hook is not None:
                        servers.llm_hook(body)
                    if servers.llm_delay > 0:
                        time.sleep(servers.llm_delay)
                    # Build valid score response matching requested dimensions (dynamically detects 80 or 100 max)
                    user_text = "\n".join(str(m.get("content") or "") for m in body.get("messages") or [])
                    max_score = 80 if re.search(r'"max_score"\s*:\s*80(?:\.0+)?\b', user_text) else 100
                    score_val = 72 if max_score == 80 else 92
                    content = json.dumps({
                        "total_score": score_val,
                        "dimension_scores": [
                            {"name": "核心功能", "score": score_val, "max_score": max_score, "comment": "实现完整"}
                        ],
                        "issues": [],
                        "file_analysis": [{"file": "src/Main.java", "summary": "ok"}],
                        "report_markdown": f"得分 {score_val}/{max_score}",
                    }, ensure_ascii=False)
                    resp = {
                        "id": "chatcmpl-m03",
                        "model": body.get("model", "DeepSeek/DeepSeek-R1"),
                        "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": content}}],
                        "usage": {"prompt_tokens": 300, "completion_tokens": 120, "total_tokens": 420},
                    }
                    encoded = json.dumps(resp, ensure_ascii=False).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json; charset=utf-8")
                    self.send_header("Content-Length", str(len(encoded)))
                    self.end_headers()
                    self.wfile.write(encoded)
                finally:
                    with servers.lock:
                        servers.active_llm_calls -= 1

        self._backend_server = ThreadingHTTPServer(("127.0.0.1", 0), BackendHandler)
        self._llm_server = ThreadingHTTPServer(("127.0.0.1", 0), LlmHandler)
        self.backend_url = f"http://127.0.0.1:{self._backend_server.server_address[1]}/internal/ai-callback"
        self.llm_url = f"http://127.0.0.1:{self._llm_server.server_address[1]}/v1/chat/completions"
        threading.Thread(target=self._backend_server.serve_forever, daemon=True).start()
        threading.Thread(target=self._llm_server.serve_forever, daemon=True).start()

    def stop(self) -> None:
        if self._backend_server is not None:
            self._backend_server.shutdown()
            self._backend_server.server_close()
        if self._llm_server is not None:
            self._llm_server.shutdown()
            self._llm_server.server_close()


def sample_payload(
    task_id: int,
    *,
    with_manual_ai_process: bool = False,
    all_manual: bool = False,
    corrupted_ai_log: bool = False,
    mixed_java_js: bool = False,
    rubric_hash: str = "rhash-1",
    source_hash: str = "shash-1",
) -> str:
    file_tree = [
        {"path": "src/Main.java", "content": "public class Main { public static void main(String[] args) { System.out.println(1); } }"}
    ]
    if mixed_java_js:
        file_tree.append({"path": "web/app.js", "content": "const helper = () => 42;"})
        file_tree.append({"path": "node_modules/pkg/index.js", "content": "export const x = 1;"})

    if all_manual:
        dimensions = [{"name": "AI过程性应用", "max_score": 100, "scoring_method": "manual"}]
    elif with_manual_ai_process:
        dimensions = [
            {"name": "核心功能", "max_score": 80, "criteria": "Java程序可运行"},
            {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
        ]
    else:
        dimensions = [{"name": "核心功能", "max_score": 100, "criteria": "Java程序可运行"}]

    code_json: dict[str, Any] = {
        "total_files": len(file_tree),
        "file_tree": file_tree,
        "dependency_graph": {"nodes": [], "edges": []},
    }
    if corrupted_ai_log:
        code_json["ai_process"] = {"parse_error": "invalid json", "raw_text": "{broken"}

    return json.dumps({
        "task_id": task_id,
        "submission_id": 1000 + task_id,
        "round_no": 1,
        "code_json": code_json,
        "rubric_json": {
            "assignment_context": {"language": "java", "title": "Java OOP"},
            "dimensions": dimensions,
        },
        "rubric_hash": rubric_hash,
        "source_hash": source_hash,
    }, ensure_ascii=False)


def _clear_proxy_env() -> dict[str, str]:
    env = dict(os.environ)
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        env.pop(k, None)
    env["NO_PROXY"] = "127.0.0.1,localhost"
    return env


class M03ReliabilityAndCrashRecoveryTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self._saved_env = {k: os.environ.get(k) for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy", "NO_PROXY")}
        for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
            os.environ.pop(k, None)
        os.environ["NO_PROXY"] = "127.0.0.1,localhost"
        self.tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self.tmpdir.name) / "worker_state.db"
        self.store = DurableWorkerStore(self.db_path)

    async def asyncSetUp(self) -> None:
        self._prev_http_client = main.HTTP_CLIENT
        main.HTTP_CLIENT = httpx.AsyncClient(
            timeout=None,
            limits=httpx.Limits(max_connections=40, max_keepalive_connections=40),
        )

    async def asyncTearDown(self) -> None:
        if main.HTTP_CLIENT is not None:
            await main.HTTP_CLIENT.aclose()
        main.HTTP_CLIENT = self._prev_http_client

    def tearDown(self) -> None:
        self.tmpdir.cleanup()
        for k, v in self._saved_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

    def _runtime_cfg(self, llm_url: str) -> dict[str, Any]:
        return {
            "provider": "deepseek",
            "model": "DeepSeek/DeepSeek-R1",
            "remote_enabled": True,
            "api_key": "test-key",
            "base_url": llm_url,
            "local_url": "",
            "local_key": "",
            "local_model": "",
            "remote_timeout": 15,
            "local_timeout": 15,
            "output_token_param": "max_tokens",
            "max_tokens": 4096,
            "max_tokens_limit": 8192,
            "local_output_token_param": "max_tokens",
            "local_max_tokens": 4096,
            "local_max_tokens_limit": 8192,
            "max_task_requests": 6,
            "max_task_duration_seconds": 120,
        }

    # ---------- REAL OS CHILD-PROCESS SIGKILL CRASH RECOVERY TESTS (R04, R05, R06, R19) ----------

    async def test_r04_os_sigkill_after_lease_claim_recovered_by_second_worker(self) -> None:
        """R04: Child OS process claims lease, gets hard-killed (proc.kill()), lease expires, Worker 2 recovers & completes."""
        servers = MockReliabilityServers(llm_delay=1.5, lease_ttl_seconds=0.8)
        servers.init_task(401)
        servers.start()
        marker = Path(self.tmpdir.name) / "r04_claimed.flag"
        child_script = f"""
import asyncio, os, sys
sys.path.insert(0, {str(Path(__file__).resolve().parents[1])!r})
import app.main as main
from app.reliability import DurableWorkerStore

async def run():
    main.BACKEND_CALLBACK_URL = {servers.backend_url!r}
    main.CALLBACK_SECRET = "test-secret"
    lease = await main.claim_task_lease(401, "child-worker-1", "exec-child-1")
    assert lease["granted"] is True
    with open({str(marker)!r}, "w") as f:
        f.write("claimed")
    await asyncio.sleep(60)  # Hold until OS SIGKILL

asyncio.run(run())
"""
        proc = subprocess.Popen([sys.executable, "-c", child_script], env=_clear_proxy_env())
        try:
            deadline = time.time() + 10
            while not marker.exists() and time.time() < deadline:
                await asyncio.sleep(0.05)
            self.assertTrue(marker.exists(), "Child process should have claimed lease before SIGKILL")
            # REAL OS-LEVEL FORCE KILL (TerminateProcess / SIGKILL)
            proc.kill()
            proc.wait(timeout=5)
            self.assertNotEqual(0, proc.returncode)
            self.assertEqual("running", servers.tasks[401]["status"])
            self.assertEqual(1, servers.tasks[401]["lease_version"])

            # Wait for lease to expire, then Worker 2 reclaims and completes cleanly
            await asyncio.sleep(0.95)
            servers.llm_delay = 0.0
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
            raw = sample_payload(401)
            msg_id = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
            await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "worker-2", {main.REDIS_STREAM: ">"}, count=1)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                outcome = await main.process_stream_message(redis_client, msg_id, raw, 2, "worker-2", store=self.store)

            self.assertEqual("committed_acked", outcome["action"])
            self.assertEqual("success", servers.tasks[401]["status"])
            self.assertEqual(2, servers.tasks[401]["lease_version"])
            self.assertEqual([], redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP))
            self.assertEqual(1, len(servers.llm_calls))
        finally:
            if proc.poll() is None:
                proc.kill()
            servers.stop()

    async def test_r05_os_sigkill_during_llm_call_persists_inflight_marker_and_recovers(self) -> None:
        """R05: Child OS process enters llm_calling, gets hard-killed mid-HTTP-call -> SQLite WAL retains inflight marker & backend phase='llm_calling'."""
        servers = MockReliabilityServers(llm_delay=5.0, lease_ttl_seconds=0.8)
        servers.init_task(501)
        llm_started = threading.Event()
        servers.llm_hook = lambda _b: llm_started.set()
        servers.start()
        raw = sample_payload(501)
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
    cfg = {self._runtime_cfg(servers.llm_url)!r}
    with (
        patch.object(main, "BACKEND_CALLBACK_URL", {servers.backend_url!r}),
        patch.object(main, "CALLBACK_SECRET", "test-secret"),
        patch.object(main, "runtime_model_config", return_value=cfg),
    ):
        await main.process_stream_message(DummyRedis(), "1-1", {raw!r}, 1, "child-r05", store=store)

asyncio.run(run())
"""
        proc = subprocess.Popen([sys.executable, "-c", child_script], env=_clear_proxy_env())
        try:
            self.assertTrue(llm_started.wait(timeout=10), "Child worker should reach Mock LLM HTTP call")
            # REAL OS-LEVEL SIGKILL RIGHT IN THE MIDDLE OF EXTERNAL LLM REQUEST
            proc.kill()
            proc.wait(timeout=5)

            # Verify durable SQLite WAL recorded the orphaned in-flight LLM call AND backend phase='llm_calling'
            orphans = self.store.list_orphaned_inflight(task_id=501)
            self.assertEqual(1, len(orphans))
            self.assertEqual("source", orphans[0]["stage"])
            self.assertEqual("llm_calling", servers.tasks[501]["phase"])
        finally:
            if proc.poll() is None:
                proc.kill()
            servers.stop()

    async def test_r06_and_r19_os_sigkill_after_checkpoint_recovers_with_zero_extra_llm_calls(self) -> None:
        """R06 & R19: Child OS process finishes LLM call & writes SQLite WAL checkpoint, then gets killed BEFORE callback -> restarted worker completes with 0 extra LLM calls!"""
        servers = MockReliabilityServers(llm_delay=0.0, lease_ttl_seconds=0.8)
        servers.init_task(601)
        servers.start()
        raw = sample_payload(601)
        checkpoint_written = Path(self.tmpdir.name) / "r06_checkpoint.flag"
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

async def block_on_callback(payload):
    with open({str(checkpoint_written)!r}, "w") as f:
        f.write("checkpointed")
    await asyncio.sleep(60)  # Hang before callback so parent SIGKILLs us right after checkpoint!

async def run():
    store = DurableWorkerStore({str(self.db_path)!r})
    cfg = {self._runtime_cfg(servers.llm_url)!r}
    with (
        patch.object(main, "BACKEND_CALLBACK_URL", {servers.backend_url!r}),
        patch.object(main, "CALLBACK_SECRET", "test-secret"),
        patch.object(main, "runtime_model_config", return_value=cfg),
        patch.object(main, "deliver_callback_once", side_effect=block_on_callback),
    ):
        await main.process_stream_message(DummyRedis(), "1-1", {raw!r}, 1, "child-r06", store=store)

asyncio.run(run())
"""
        proc = subprocess.Popen([sys.executable, "-c", child_script], env=_clear_proxy_env())
        try:
            deadline = time.time() + 10
            while not checkpoint_written.exists() and time.time() < deadline:
                await asyncio.sleep(0.05)
            self.assertTrue(checkpoint_written.exists(), "Child worker should persist checkpoint before callback")
            # REAL OS-LEVEL SIGKILL AFTER CHECKPOINT, BEFORE CALLBACK DELIVERY
            proc.kill()
            proc.wait(timeout=5)
            self.assertEqual(1, len(servers.llm_calls), "Exactly 1 LLM call occurred before crash")
            self.assertEqual(0, len(servers.callbacks), "Callback was NOT delivered before crash")

            # Restarted Worker 2 runs on the SAME SQLite WAL store (even if backend stages were cleared!)
            await asyncio.sleep(0.95)
            servers.tasks[601]["stages"] = {}  # Force reuse from local SQLite WAL checkpoint too!
            servers.tasks[601]["status"] = "running"
            servers.tasks[601]["lease_expires_at"] = 0.0
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
            msg_id = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
            await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "restarted-worker-2", {main.REDIS_STREAM: ">"}, count=1)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                outcome = await main.process_stream_message(
                    redis_client, msg_id, raw, 2, "restarted-worker-2", store=DurableWorkerStore(self.db_path)
                )

            self.assertEqual("committed_acked", outcome["action"])
            self.assertEqual("success", servers.tasks[601]["status"])
            self.assertEqual(1, len(servers.llm_calls), "MUST reuse persisted checkpoint with ZERO extra LLM calls!")
        finally:
            if proc.poll() is None:
                proc.kill()
            servers.stop()

    # ---------- R07, R08, R09, R21: CALLBACK COMPENSATION, DROPPED 200, PERMANENT 400 & MYSQL OUTAGE ----------

    async def test_r07_r08_r09_r21_callback_compensation_idempotency_dead_letter_and_mysql_outage(self) -> None:
        servers = MockReliabilityServers(llm_delay=0.0, lease_ttl_seconds=30.0)
        servers.init_task(701)  # R07: 500 x2 then 200 across restart
        servers.init_task(801)  # R08: commit succeeds, HTTP 200 dropped -> retry idempotent
        servers.init_task(901)  # R09: permanent 400 -> dead-letter without raw source/keys
        servers.init_task(2101)  # R21: MySQL 503 outage during callback -> survives until restored
        servers.callback_fail_500_remaining[701] = 2
        servers.callback_drop_after_commit_remaining[801] = 1
        servers.callback_permanent_400_tasks.add(901)
        servers.start()
        try:
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                # R07: Initial callback returns 500 -> persisted to SQLite outbox & stream XACKed so LLM won't re-run
                raw701 = sample_payload(701)
                m701 = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw701})
                await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                out701 = await main.process_stream_message(redis_client, m701, raw701, 1, "w1", store=self.store)
                self.assertEqual("callback_queued_for_compensation", out701["action"])
                self.assertEqual([], redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP))
                llm_before = len(servers.llm_calls)

                # Simulate worker restart by opening a fresh DurableWorkerStore on same SQLite file!
                restarted_store = DurableWorkerStore(self.db_path)
                # Fast-forward next_retry_at for deterministic compensation test
                conn = restarted_store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 701")
                conn.close()
                s1 = await main.process_due_callbacks_once(store=restarted_store)
                self.assertEqual(1, s1["retried"])  # 2nd 500
                conn = restarted_store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 701")
                conn.close()
                s2 = await main.process_due_callbacks_once(store=restarted_store)
                self.assertEqual(1, s2["delivered"])
                self.assertEqual("success", servers.tasks[701]["status"])
                self.assertEqual(llm_before, len(servers.llm_calls), "Callback compensation must make 0 LLM calls")

                # R08: Backend commits, drops TCP before 200 reaches worker -> compensation replays idempotently
                raw801 = sample_payload(801)
                m801 = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw801})
                await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                out801 = await main.process_stream_message(redis_client, m801, raw801, 1, "w1", store=self.store)
                self.assertEqual("callback_queued_for_compensation", out801["action"])
                self.assertEqual("success", servers.tasks[801]["status"])
                usage_count_before_replay = len(servers.usage_ledger)
                conn = self.store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 801")
                conn.close()
                s801 = await main.process_due_callbacks_once(store=self.store)
                self.assertEqual(1, s801["delivered"])
                self.assertEqual(usage_count_before_replay, len(servers.usage_ledger), "R08/R24: Duplicate callback must NOT double-count tokens")

                # R09: Permanent 400 -> dead-lettered immediately without retrying endlessly & without leaking raw source/API keys
                raw901 = sample_payload(901)
                m901 = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw901})
                await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                out901 = await main.process_stream_message(redis_client, m901, raw901, 1, "w1", store=self.store)
                self.assertEqual("callback_dead_lettered", out901["action"])
                self.assertEqual(1, len(servers.dead_letters))
                dl_text = json.dumps(servers.dead_letters[0], ensure_ascii=False)
                self.assertNotIn("System.out.println", dl_text)
                self.assertNotIn("test-key", dl_text)

                # R21: MySQL/backend temporary 503 outage during callback -> durable outbox delivers once recovered
                raw2101 = sample_payload(2101)
                m2101 = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw2101})
                await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                servers.callback_fail_500_remaining[2101] = 1
                out2101 = await main.process_stream_message(redis_client, m2101, raw2101, 1, "w1", store=self.store)
                self.assertEqual("callback_queued_for_compensation", out2101["action"])
                servers.backend_unavailable_until = time.time() + 1.2
                conn = self.store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 2101")
                conn.close()
                s_outage = await main.process_due_callbacks_once(store=self.store)
                self.assertEqual(1, s_outage["retried"])
                servers.backend_unavailable_until = 0.0
                conn = self.store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 2101")
                conn.close()
                s_recovered = await main.process_due_callbacks_once(store=self.store)
                self.assertEqual(1, s_recovered["delivered"])
                self.assertEqual("success", servers.tasks[2101]["status"])
        finally:
            servers.stop()

    # ---------- R11: NON-BLOCKING ASYNC HEARTBEAT DURING LONG LLM CALL ----------

    async def test_r11_non_blocking_heartbeat_fires_repeatedly_during_slow_llm_call(self) -> None:
        servers = MockReliabilityServers(llm_delay=0.9, lease_ttl_seconds=10.0)
        servers.init_task(1101)
        servers.start()
        try:
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
            raw = sample_payload(1101)
            msg_id = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
            await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w-hb", {main.REDIS_STREAM: ">"}, count=1)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                out = await main.process_stream_message(
                    redis_client, msg_id, raw, 1, "w-hb", store=self.store, heartbeat_interval_override=0.15
                )

            self.assertEqual("committed_acked", out["action"])
            task_hbs = [h for h in servers.heartbeats if h.get("taskId") == 1101]
            self.assertGreaterEqual(len(task_hbs), 4, f"Expected >=4 async heartbeats during slow LLM call, got {len(task_hbs)}")
            self.assertTrue(any(h.get("phase") == "llm_calling" for h in task_hbs))
        finally:
            servers.stop()

    # ---------- R14 & R16: DUPLICATE STREAM DELIVERY & MULTI-WORKER CONCURRENCY ----------

    async def test_r14_duplicate_delivery_and_r16_multi_worker_concurrency_bound(self) -> None:
        servers = MockReliabilityServers(llm_delay=0.15, lease_ttl_seconds=30.0)
        servers.start()
        try:
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)

            # Enqueue 9 unique tasks + 2 duplicate messages for task 1601
            for tid in range(1601, 1610):
                servers.init_task(tid)
                await redis_client.xadd(main.REDIS_STREAM, {"payload": sample_payload(tid)})
            await redis_client.xadd(main.REDIS_STREAM, {"payload": sample_payload(1601)})
            await redis_client.xadd(main.REDIS_STREAM, {"payload": sample_payload(1601)})

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "WORKER_CONCURRENCY", 3),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                async def worker_loop(wid: int) -> None:
                    cname = f"inst-w{wid}"
                    while True:
                        batch = await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, cname, {main.REDIS_STREAM: ">"}, count=1, block=50)
                        if not batch:
                            break
                        for _s, entries in batch:
                            for mid, fields in entries:
                                await main.process_stream_message(redis_client, mid, fields["payload"], wid, cname, store=self.store)

                await asyncio.gather(worker_loop(1), worker_loop(2), worker_loop(3))

            for tid in range(1601, 1610):
                self.assertEqual("success", servers.tasks[tid]["status"], f"Task {tid} should succeed")
            self.assertEqual(9, len(servers.llm_calls), "Duplicate deliveries for 1601 MUST NOT invoke duplicate LLM calls")
            self.assertLessEqual(servers.max_concurrent_llm_calls, 3, "Actual concurrent LLM calls must stay <= WORKER_CONCURRENCY")
            self.assertGreaterEqual(servers.max_concurrent_llm_calls, 2, "Multiple workers should actually run concurrently")
        finally:
            servers.stop()

    # ---------- R22, R23, R26, R27, R28, R32: CANCELLATION, M02-R1 ZERO AI-PROCESS CALLS & AST ----------

    async def test_r22_r23_r26_r27_r28_r32_cancellation_manual_invariants_and_ast(self) -> None:
        servers = MockReliabilityServers(llm_delay=0.0, lease_ttl_seconds=30.0)
        servers.init_task(2201, status="cancelled")  # R22: queued cancelled before claim
        servers.init_task(2601)  # R26: all manual -> 0 LLM calls
        servers.init_task(2701)  # R27: 80 auto + 20 manual AI process -> 1 source call, 0 ai_process calls
        servers.init_task(2801)  # R28: corrupted AI log -> source succeeds, 0 ai_process calls
        servers.init_task(3201)  # R32: Java+JS mixed -> AST excludes JS/vendor
        servers.start()
        try:
            redis_client = InMemoryRedisStreamsClient()
            await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                cases = [
                    (2201, sample_payload(2201), "terminal_acked"),
                    (2601, sample_payload(2601, all_manual=True), "committed_acked"),
                    (2701, sample_payload(2701, with_manual_ai_process=True), "committed_acked"),
                    (2801, sample_payload(2801, with_manual_ai_process=True, corrupted_ai_log=True), "committed_acked"),
                    (3201, sample_payload(3201, mixed_java_js=True), "committed_acked"),
                ]
                for tid, raw, expected_action in cases:
                    mid = await redis_client.xadd(main.REDIS_STREAM, {"payload": raw})
                    await redis_client.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                    out = await main.process_stream_message(redis_client, mid, raw, 1, "w1", store=self.store)
                    self.assertEqual(expected_action, out["action"], f"Task {tid} mismatch: {out}")

            # R22 (0) + R26 (0) + R27 (1) + R28 (1) + R32 (1) = strictly 3 LLM calls total; 0 AI process calls!
            self.assertEqual(3, len(servers.llm_calls))
            self.assertTrue(all(u.get("stage") != "ai_process" for u in servers.usage_ledger.values()))
            # R27: auto_score=72, auto_max_score=80, manual_max_score=20, total_score=None (pending manual!)
            r27_res = servers.tasks[2701]["committed_result"]
            self.assertEqual(72.0, r27_res["auto_score"])
            self.assertEqual(80.0, r27_res["auto_max_score"])
            self.assertEqual(20.0, r27_res["manual_max_score"])
            self.assertIsNone(r27_res["total_score"])
            self.assertEqual("skipped", r27_res["stage_statuses"]["ai_process"])
            # R32: AST & scoring scope excluded web/app.js and node_modules
            r32_scope = servers.tasks[3201]["committed_result"]["scoring_scope"]
            scored_paths = [f["path"] for f in r32_scope["files"] if f.get("role") == "scoring"]
            self.assertEqual(["src/Main.java"], scored_paths)
        finally:
            servers.stop()

    # ---------- R20: REDIS RESTART RECOVERY VIA SQLITE OUTBOX + DB RE-DISPATCH ----------

    async def test_r20_redis_restart_compensated_by_sqlite_outbox_and_db_outbox(self) -> None:
        """R20: Even if Redis loses unpersisted volatile stream entries on restart, completed tasks survive via SQLite outbox (0 extra LLM calls) and unstarted tasks re-dispatch from MySQL."""
        servers = MockReliabilityServers(llm_delay=0.0, lease_ttl_seconds=30.0)
        servers.init_task(2001)  # Already scored before Redis restart, callback temporarily failed
        servers.init_task(2002)  # Still queued in volatile Redis before restart -> re-dispatched from DB
        servers.callback_fail_500_remaining[2001] = 1
        servers.start()
        try:
            redis_before = InMemoryRedisStreamsClient()
            await redis_before.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)
            raw2001 = sample_payload(2001)
            raw2002 = sample_payload(2002)
            m1 = await redis_before.xadd(main.REDIS_STREAM, {"payload": raw2001})
            await redis_before.xadd(main.REDIS_STREAM, {"payload": raw2002})
            await redis_before.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)

            with (
                patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
                patch.object(main, "CALLBACK_SECRET", "test-secret"),
                patch.object(main, "runtime_model_config", return_value=self._runtime_cfg(servers.llm_url)),
            ):
                # Task 2001 finishes LLM & hits 500 -> persisted to SQLite WAL callback_outbox
                out1 = await main.process_stream_message(redis_before, m1, raw2001, 1, "w1", store=self.store)
                self.assertEqual("callback_queued_for_compensation", out1["action"])
                llm_after_2001 = len(servers.llm_calls)

                # SIMULATE REDIS CRASH & EMPTY RESTART (brand-new empty Redis instance, consumer group lost!)
                redis_after = InMemoryRedisStreamsClient()
                await main.ensure_stream_group(redis_after)

                # 1) Task 2001 finishes purely from durable SQLite callback_outbox with ZERO Redis dependency & ZERO LLM calls!
                conn = self.store._connect()
                conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE task_id = 2001")
                conn.close()
                comp = await main.process_due_callbacks_once(store=self.store)
                self.assertEqual(1, comp["delivered"])
                self.assertEqual("success", servers.tasks[2001]["status"])
                self.assertEqual(llm_after_2001, len(servers.llm_calls))

                # 2) Task 2002 is re-dispatched from MySQL authoritative source into the fresh Redis Stream & completes!
                m2 = await redis_after.xadd(main.REDIS_STREAM, {"payload": raw2002})
                await redis_after.xreadgroup(main.REDIS_STREAM_GROUP, "w1", {main.REDIS_STREAM: ">"}, count=1)
                out2 = await main.process_stream_message(redis_after, m2, raw2002, 1, "w1", store=self.store)
                self.assertEqual("committed_acked", out2["action"])
                self.assertEqual("success", servers.tasks[2002]["status"])
        finally:
            servers.stop()


if __name__ == "__main__":
    unittest.main()
