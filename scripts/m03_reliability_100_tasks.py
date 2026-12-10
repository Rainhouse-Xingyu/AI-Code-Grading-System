"""M03 120-Task Synthetic Reliability & Fault-Injection Harness.

Runs >= 100 synthetic grading tasks through the REAL model-service/app/main.py worker pipeline,
SQLite WAL DurableWorkerStore, local HTTP Mock Backend (lease/heartbeat/checkpoint/callback/dead-letter),
and local HTTP Mock OpenAI server with injected latencies, transient/permanent LLM failures,
callback 500s, dropped HTTP 200s, permanent 400s, duplicate Stream deliveries, cancellations,
and M02-R1 manual/80-20 tasks.
"""

from __future__ import annotations

import asyncio
import json
import os
import random
import re
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest.mock import patch

import httpx

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "model-service"))
sys.path.insert(0, str(ROOT / "model-service" / "tests"))

import app.main as main
from app.reliability import DurableWorkerStore
from test_m03_reliability_and_recovery import InMemoryRedisStreamsClient, sample_payload


class SyntheticReliabilityBackendAndLlm:
    def __init__(self, *, seed: int = 20260303) -> None:
        self.rng = random.Random(seed)
        self.lock = threading.RLock()
        self.tasks: dict[int, dict[str, Any]] = {}
        self.usage_ledger: dict[str, dict[str, Any]] = {}
        self.dead_letters: list[dict[str, Any]] = []
        self.llm_calls_by_task: dict[int, int] = {}
        self.total_llm_calls = 0
        self.transient_llm_503_remaining: dict[int, int] = {}
        self.permanent_llm_404_tasks: set[int] = set()
        self.callback_fail_500_remaining: dict[int, int] = {}
        self.callback_drop_after_commit_remaining: dict[int, int] = {}
        self.callback_permanent_400_tasks: set[int] = set()
        self.active_llm = 0
        self.max_concurrent_llm = 0
        self.duplicate_lease_rejections = 0
        self.duplicate_terminal_rejections = 0
        self.callback_replays_idempotent = 0
        self._backend: ThreadingHTTPServer | None = None
        self._llm: ThreadingHTTPServer | None = None
        self.backend_url = ""
        self.llm_url = ""

    def init_task(self, task_id: int, status: str = "queued") -> None:
        with self.lock:
            self.tasks[task_id] = {
                "status": status,
                "worker_id": None,
                "execution_id": None,
                "lease_version": 0,
                "lease_expires_at": 0.0,
                "stages": {},
                "committed_result": None,
            }

    def start(self) -> None:
        env = self

        class BackendHandler(BaseHTTPRequestHandler):
            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def _read(self) -> dict[str, Any]:
                n = int(self.headers.get("Content-Length", "0"))
                return json.loads(self.rfile.read(n).decode("utf-8")) if n > 0 else {}

            def _send(self, code: int, payload: dict[str, Any]) -> None:
                data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self) -> None:  # noqa: N802
                body = self._read()
                if self.path == "/internal/ai-tasks/claim-lease":
                    tid = int(body["taskId"])
                    now = time.time()
                    with env.lock:
                        t = env.tasks[tid]
                        if t["status"] in ("cancelled", "success", "failed"):
                            if t["status"] in ("success", "failed"):
                                env.duplicate_terminal_rejections += 1
                            self._send(200, {"code": 0, "data": {"granted": False, "reason": f"terminal_{t['status']}"}})
                            return
                        if t["status"] == "running" and t["lease_expires_at"] > now:
                            env.duplicate_lease_rejections += 1
                            self._send(200, {"code": 0, "data": {"granted": False, "reason": "lease_held_by_other_worker"}})
                            return
                        t["status"] = "running"
                        t["worker_id"] = body["workerId"]
                        t["execution_id"] = body["executionId"]
                        t["lease_version"] += 1
                        t["lease_expires_at"] = now + 30.0
                        self._send(200, {"code": 0, "data": {
                            "granted": True,
                            "reason": "granted",
                            "leaseVersion": t["lease_version"],
                            "executionId": t["execution_id"],
                            "heartbeatIntervalSeconds": 5,
                            "existingStages": dict(t["stages"]),
                        }})
                    return

                if self.path == "/internal/ai-tasks/heartbeat":
                    tid = int(body["taskId"])
                    with env.lock:
                        t = env.tasks[tid]
                        if t["status"] == "cancelled":
                            self._send(200, {"code": 0, "data": {"renewed": False, "cancelled": True, "leaseLost": False}})
                            return
                        if t["execution_id"] != body.get("executionId") or t["lease_version"] != body.get("leaseVersion"):
                            self._send(200, {"code": 0, "data": {"renewed": False, "cancelled": False, "leaseLost": True}})
                            return
                        t["lease_expires_at"] = time.time() + 30.0
                        self._send(200, {"code": 0, "data": {"renewed": True, "cancelled": False, "leaseLost": False}})
                    return

                if self.path == "/internal/ai-stage-checkpoint":
                    tid = int(body["taskId"])
                    with env.lock:
                        t = env.tasks[tid]
                        if body.get("stageResult") is not None:
                            t["stages"][body["stage"]] = {"status": body["status"], "result": body["stageResult"]}
                        for u in body.get("callUsages") or []:
                            key = f"task:{tid}:exec:{u.get('execution_id')}:attempt:{u.get('attempt_index')}:{u.get('stage')}"
                            env.usage_ledger.setdefault(key, u)
                    self._send(200, {"code": 0, "data": {"saved": True}})
                    return

                if self.path == "/internal/ai-dead-letter":
                    with env.lock:
                        env.dead_letters.append(dict(body))
                        tid = int(body["taskId"])
                        if env.tasks[tid]["status"] not in ("success", "cancelled"):
                            env.tasks[tid]["status"] = "failed"
                    self._send(200, {"code": 0, "data": {"recorded": True}})
                    return

                if self.path == "/internal/ai-callback":
                    tid = int(body["taskId"])
                    with env.lock:
                        if tid in env.callback_permanent_400_tasks:
                            self._send(400, {"code": 400, "message": "Permanent 400 validation error"})
                            return
                        if env.callback_fail_500_remaining.get(tid, 0) > 0:
                            env.callback_fail_500_remaining[tid] -= 1
                            self._send(500, {"code": 500, "message": "Transient callback 500"})
                            return
                        res = body.get("result") or {}
                        for u in res.get("call_usages") or []:
                            key = f"task:{tid}:exec:{u.get('execution_id')}:attempt:{u.get('attempt_index')}:{u.get('stage')}"
                            env.usage_ledger.setdefault(key, u)
                        t = env.tasks[tid]
                        exec_id = str(body.get("executionId") or "")
                        if t["status"] == "cancelled":
                            outcome = "ignored_cancelled"
                        elif t["status"] in ("success", "failed") and exec_id and exec_id == t["execution_id"] and t["committed_result"] is not None:
                            env.callback_replays_idempotent += 1
                            outcome = "already_applied"
                        else:
                            is_fallback = res.get("model_name") == "fallback-local"
                            t["status"] = "failed" if (body.get("status") != "success" or is_fallback) else "success"
                            t["committed_result"] = res
                            outcome = "committed"
                        if env.callback_drop_after_commit_remaining.get(tid, 0) > 0:
                            env.callback_drop_after_commit_remaining[tid] -= 1
                            self.connection.close()
                            return
                        self._send(200, {"code": 0, "data": {"id": tid, "status": t["status"], "outcome": outcome, "committed": True}})
                    return

                self._send(404, {"code": 404})

        class LlmHandler(BaseHTTPRequestHandler):
            def address_string(self) -> str:
                return self.client_address[0]

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                n = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(n).decode("utf-8")) if n > 0 else {}
                user_text = "\n".join(str(m.get("content") or "") for m in body.get("messages") or [])
                m_tag = re.search(r"TASKTAG_(\d+)", user_text)
                tid = int(m_tag.group(1)) if m_tag else 0
                with env.lock:
                    env.active_llm += 1
                    env.max_concurrent_llm = max(env.max_concurrent_llm, env.active_llm)
                    env.total_llm_calls += 1
                    env.llm_calls_by_task[tid] = env.llm_calls_by_task.get(tid, 0) + 1
                    fail_404 = tid in env.permanent_llm_404_tasks
                    fail_503 = env.transient_llm_503_remaining.get(tid, 0) > 0
                    if fail_503:
                        env.transient_llm_503_remaining[tid] -= 1
                    delay = env.rng.uniform(0.01, 0.05)
                try:
                    time.sleep(delay)
                    if fail_404:
                        err = json.dumps({"error": {"message": "model not found"}}).encode("utf-8")
                        self.send_response(404)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(err)))
                        self.end_headers()
                        self.wfile.write(err)
                        return
                    if fail_503:
                        err = json.dumps({"error": {"message": "upstream busy"}}).encode("utf-8")
                        self.send_response(503)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(err)))
                        self.end_headers()
                        self.wfile.write(err)
                        return
                    max_score = 80 if re.search(r'"max_score"\s*:\s*80(?:\.0+)?\b', user_text) else 100
                    score_val = 74 if max_score == 80 else 91
                    content = json.dumps({
                        "total_score": score_val,
                        "dimension_scores": [{"name": "核心功能", "score": score_val, "max_score": max_score, "comment": "ok"}],
                        "issues": [],
                        "file_analysis": [{"file": "src/Main.java", "summary": "ok"}],
                        "report_markdown": f"score={score_val}/{max_score}",
                    }, ensure_ascii=False)
                    resp = {
                        "id": f"chatcmpl-{tid}",
                        "model": "DeepSeek/DeepSeek-R1",
                        "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": content}}],
                        "usage": {"prompt_tokens": 250, "completion_tokens": 100, "total_tokens": 350},
                    }
                    encoded = json.dumps(resp, ensure_ascii=False).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(encoded)))
                    self.end_headers()
                    self.wfile.write(encoded)
                finally:
                    with env.lock:
                        env.active_llm -= 1

        self._backend = ThreadingHTTPServer(("127.0.0.1", 0), BackendHandler)
        self._llm = ThreadingHTTPServer(("127.0.0.1", 0), LlmHandler)
        self.backend_url = f"http://127.0.0.1:{self._backend.server_address[1]}/internal/ai-callback"
        self.llm_url = f"http://127.0.0.1:{self._llm.server_address[1]}/v1/chat/completions"
        threading.Thread(target=self._backend.serve_forever, daemon=True).start()
        threading.Thread(target=self._llm.serve_forever, daemon=True).start()

    def stop(self) -> None:
        if self._backend:
            self._backend.shutdown()
            self._backend.server_close()
        if self._llm:
            self._llm.shutdown()
            self._llm.server_close()


def tagged_payload(task_id: int, *, with_manual_ai: bool = False, all_manual: bool = False) -> str:
    raw = json.loads(sample_payload(task_id, with_manual_ai_process=with_manual_ai, all_manual=all_manual))
    raw["code_json"]["file_tree"][0]["content"] = (
        f"// TASKTAG_{task_id}\npublic class Main {{ public static void main(String[] args) {{ System.out.println({task_id}); }} }}"
    )
    return json.dumps(raw, ensure_ascii=False)


async def run_harness(total_tasks: int = 120, concurrency: int = 5) -> dict[str, Any]:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    servers = SyntheticReliabilityBackendAndLlm()
    servers.start()
    started = time.monotonic()

    with tempfile.TemporaryDirectory() as tmpdir:
        store = DurableWorkerStore(Path(tmpdir) / "harness_state.db")
        redis_client = InMemoryRedisStreamsClient()
        await redis_client.xgroup_create(main.REDIS_STREAM, main.REDIS_STREAM_GROUP, mkstream=True)

        # Configure fault matrix across 120 synthetic tasks:
        # 1..5: cancelled in queue (0 LLM)
        # 6..10: all-manual template (0 LLM)
        # 11..40: 80/20 auto + manual AI process (30 tasks, 0 AI-process LLM calls)
        # 41..50: transient LLM 503 x1 -> bounded retry succeeds (10 tasks -> +10 retry calls)
        # 51..55: permanent LLM 404 -> fails cleanly without retry (5 tasks)
        # 56..70: callback HTTP 500 x2 -> durable SQLite outbox compensation (15 tasks, 0 extra LLM)
        # 71..80: callback committed then HTTP 200 dropped -> idempotent compensation (10 tasks, 0 dup tokens)
        # 81..83: permanent callback HTTP 400 -> dead-lettered cleanly (3 tasks)
        # 84..88: pre-persisted SQLite source_llm checkpoint (simulates crash recovery -> 0 LLM calls!)
        # 89..120: normal clean tasks (32 tasks)
        # PLUS 12 duplicate Stream deliveries injected for tasks 89..100!
        cancelled_ids = set(range(1, 6))
        all_manual_ids = set(range(6, 11))
        auto_manual_ids = set(range(11, 41))
        llm_503_ids = set(range(41, 51))
        llm_404_ids = set(range(51, 56))
        cb_500_ids = set(range(56, 71))
        cb_drop_ids = set(range(71, 81))
        cb_400_ids = set(range(81, 84))
        checkpointed_ids = set(range(84, 89))
        duplicate_delivery_ids = list(range(89, 101))

        for tid in range(1, total_tasks + 1):
            servers.init_task(tid, status="cancelled" if tid in cancelled_ids else "queued")
            if tid in llm_503_ids:
                servers.transient_llm_503_remaining[tid] = 1
            if tid in llm_404_ids:
                servers.permanent_llm_404_tasks.add(tid)
            if tid in cb_500_ids:
                servers.callback_fail_500_remaining[tid] = 2
            if tid in cb_drop_ids:
                servers.callback_drop_after_commit_remaining[tid] = 1
            if tid in cb_400_ids:
                servers.callback_permanent_400_tasks.add(tid)

            payload_str = tagged_payload(
                tid,
                with_manual_ai=(tid in auto_manual_ids),
                all_manual=(tid in all_manual_ids),
            )
            if tid in checkpointed_ids:
                # Pre-save durable SQLite checkpoint as if previous worker crashed right after LLM!
                store.save_stage_checkpoint(
                    task_id=tid,
                    round_no=1,
                    stage=main.STAGE_SOURCE_LLM,
                    status=main.STAGE_STATUS_SUCCESS,
                    execution_id=f"prev-{tid}",
                    rubric_hash="rhash-1",
                    source_hash="shash-1",
                    scope_id="",
                    result={
                        "model_name": "DeepSeek/DeepSeek-R1",
                        "model_source": "deepseek",
                        "total_score": 91.0,
                        "dimension_scores": [{"name": "核心功能", "score": 91.0, "max_score": 100.0, "comment": "reused"}],
                        "issues": [],
                        "file_analysis": [],
                        "report_markdown": "recovered from checkpoint",
                        "token_usage": 350,
                    },
                    call_usages=[],
                )
            await redis_client.xadd(main.REDIS_STREAM, {"payload": payload_str})
            # Inject half of duplicate Stream deliveries immediately adjacent (tests active lease rejection!)
            if tid in range(89, 95):
                await redis_client.xadd(main.REDIS_STREAM, {"payload": payload_str})

        # Inject remaining 6 duplicate Stream deliveries at tail (tests terminal-state dedup!)
        for tid in range(95, 101):
            await redis_client.xadd(main.REDIS_STREAM, {"payload": tagged_payload(tid)})

        cfg = {
            "provider": "deepseek",
            "model": "DeepSeek/DeepSeek-R1",
            "remote_enabled": True,
            "api_key": "harness-key",
            "base_url": servers.llm_url,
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

        with (
            patch.object(main, "BACKEND_CALLBACK_URL", servers.backend_url),
            patch.object(main, "CALLBACK_SECRET", "harness-secret"),
            patch.object(main, "WORKER_CONCURRENCY", concurrency),
            patch.object(main, "DEEPSEEK_RETRY_DELAYS", (0.01, 0.02)),
            patch.object(main, "runtime_model_config", return_value=cfg),
        ):
            prev_client = main.HTTP_CLIENT
            main.HTTP_CLIENT = httpx.AsyncClient(
                timeout=None,
                limits=httpx.Limits(max_connections=40, max_keepalive_connections=40),
            )
            try:
                async def worker_coro(wid: int) -> None:
                    cname = f"harness-w{wid}"
                    while True:
                        batch = await redis_client.xreadgroup(
                            main.REDIS_STREAM_GROUP, cname, {main.REDIS_STREAM: ">"}, count=1, block=80
                        )
                        if not batch:
                            break
                        for _s, entries in batch:
                            for mid, fields in entries:
                                await main.process_stream_message(
                                    redis_client, mid, fields["payload"], wid, cname, store=store
                                )

                await asyncio.gather(*(worker_coro(i) for i in range(1, concurrency + 1)))

                # Drain durable SQLite callback compensation outbox (0 LLM calls!)
                llm_before_comp = servers.total_llm_calls
                for _round in range(5):
                    conn = store._connect()
                    conn.execute("UPDATE callback_outbox SET next_retry_at = 0 WHERE status = 'pending'")
                    conn.close()
                    stats = await main.process_due_callbacks_once(store=store, limit=100)
                    if stats["checked"] == 0:
                        break
                llm_during_comp = servers.total_llm_calls - llm_before_comp
            finally:
                await main.HTTP_CLIENT.aclose()
                main.HTTP_CLIENT = prev_client

        elapsed = round(time.monotonic() - started, 3)
        status_counts: dict[str, int] = {}
        for t in servers.tasks.values():
            st = t["status"]
            status_counts[st] = status_counts.get(st, 0) + 1

        terminal = status_counts.get("success", 0) + status_counts.get("failed", 0) + status_counts.get("cancelled", 0)
        permanently_stuck = total_tasks - terminal
        expected_success_tasks = total_tasks - len(cancelled_ids) - len(llm_404_ids) - len(cb_400_ids)
        # LLM calls expected: all tasks EXCEPT cancelled (5), all_manual (5), pre-checkpointed (5) = 105 tasks * 1 + 10 transient 503 retries = 115
        expected_llm_calls = (total_tasks - len(cancelled_ids) - len(all_manual_ids) - len(checkpointed_ids)) + len(llm_503_ids)
        ai_process_calls = sum(1 for u in servers.usage_ledger.values() if u.get("stage") == "ai_process")
        # Tasks whose callback succeeded or checkpoint saved usage: all tasks with LLM calls minus 3 permanent callback-400 tasks (which STILL saved usage during stage checkpoint!)
        # Actually stage checkpoint ran for all LLM-called tasks, so EVERY single LLM call (115) is in usage_ledger!
        expected_ledger_rows = expected_llm_calls
        non_cancelled = total_tasks - status_counts.get("cancelled", 0)
        completion_rate = round((terminal * 100.0) / total_tasks, 2)
        success_rate = round((status_counts.get("success", 0) * 100.0) / non_cancelled, 2) if non_cancelled else 0.0
        store_stats = store.stats()

        summary = {
            "total_tasks": total_tasks,
            "configured_concurrency": concurrency,
            "elapsed_seconds": elapsed,
            "status_counts": status_counts,
            "permanently_stuck_tasks": permanently_stuck,
            "expected_success_tasks": expected_success_tasks,
            "actual_success_tasks": status_counts.get("success", 0),
            "dead_letter_tasks": len(servers.dead_letters),
            "duplicate_stream_deliveries_injected": len(duplicate_delivery_ids),
            "duplicate_lease_rejections": servers.duplicate_lease_rejections,
            "duplicate_terminal_rejections": servers.duplicate_terminal_rejections,
            "total_duplicate_deliveries_blocked": servers.duplicate_lease_rejections + servers.duplicate_terminal_rejections,
            "callback_replays_idempotent": servers.callback_replays_idempotent,
            "expected_llm_calls": expected_llm_calls,
            "actual_llm_calls": servers.total_llm_calls,
            "llm_calls_during_callback_compensation": llm_during_comp,
            "duplicate_llm_calls_from_transient_503_retry": len(llm_503_ids),
            "unexpected_duplicate_llm_calls": servers.total_llm_calls - expected_llm_calls,
            "ai_process_llm_calls": ai_process_calls,
            "lost_results": max(0, expected_success_tasks - status_counts.get("success", 0)),
            "unrecoverable_tasks": permanently_stuck,
            "token_ledger_rows": len(servers.usage_ledger),
            "expected_token_ledger_rows": expected_ledger_rows,
            "token_ledger_exact_match": len(servers.usage_ledger) == expected_ledger_rows,
            "max_actual_concurrent_llm_calls": servers.max_concurrent_llm,
            "concurrency_within_limit": servers.max_concurrent_llm <= concurrency,
            "batch_completion_rate": completion_rate,
            "batch_success_rate": success_rate,
            "pending_outbox_after_drain": store_stats["pending_callbacks"],
            "redis_pending_after_run": len(redis_client.pending_ids(main.REDIS_STREAM, main.REDIS_STREAM_GROUP)),
        }

    servers.stop()
    return summary


if __name__ == "__main__":
    result = asyncio.run(run_harness(total_tasks=120, concurrency=5))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    assert result["permanently_stuck_tasks"] == 0, "Zero permanently stuck tasks required"
    assert result["lost_results"] == 0, "Zero lost results required"
    assert result["unexpected_duplicate_llm_calls"] == 0, "Zero unexpected duplicate LLM calls required"
    assert result["llm_calls_during_callback_compensation"] == 0, "Zero LLM calls during callback compensation"
    assert result["ai_process_llm_calls"] == 0, "Zero AI process LLM calls (M02-R1 invariant)"
    assert result["token_ledger_exact_match"] is True, "Token ledger must match exact LLM calls"
    assert result["concurrency_within_limit"] is True, "Concurrency must stay <= configured limit"
    assert result["batch_completion_rate"] == 100.0, "Batch completion must reach 100%"
    assert result["batch_success_rate"] < 100.0, "Batch with injected failures must report success_rate < 100%"
    assert result["pending_outbox_after_drain"] == 0, "All compensatable callbacks must drain"
