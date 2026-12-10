"""Controllable Mock OpenAI-compatible HTTP server for isolated Docker E2E & 700-student capacity tests.

Features:
- Dynamic rubric dimension extraction from system/user prompt JSON (works for 1-dim, 80/20, 29-dim all-selected, and adaptive sub-groups)
- Tag-based deterministic fault injection via M04TAG_<tag> / M03TAG_<tag> markers embedded in synthetic student source code
- Supports: normal, legit_zero, incomplete_dims, content_null, finish_reason_length, http_404, http_413, http_429 (Retry-After), http_503
- M04 adaptive batching modes: http_413_if_dims_gt, finish_reason_length_if_dims_gt, fail_second_group_once
- M04 token accounting: reasoning_effort (reasoning vs non_reasoning breakdown) & optional simulated prompt cache hit/miss reporting
- Zero real paid LLM calls, zero external network calls
"""

from __future__ import annotations

import json
import os
import re
import threading
import time
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any


class MockOpenAIState:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.calls: list[dict[str, Any]] = []
        self.active_calls = 0
        self.max_concurrent_calls = 0
        self.default_delay = 0.01
        self.simulate_cache_hit = False
        self.rules: dict[str, dict[str, Any]] = {}
        self.global_mode: str = "normal"
        self.global_remaining: int = 0
        self.model_404_models: set[str] = set()
        self.group_fail_seen: set[str] = set()
        self.mode_counts: Counter[str] = Counter()
        self.model_counts: Counter[str] = Counter()
        self.totals: dict[str, int] = {
            "prompt_tokens": 0,
            "completion_tokens": 0,
            "reasoning_tokens": 0,
            "cached_prompt_tokens": 0,
            "total_tokens": 0,
        }

    def reset(self) -> None:
        with self.lock:
            self.calls.clear()
            self.active_calls = 0
            self.max_concurrent_calls = 0
            self.default_delay = 0.01
            self.simulate_cache_hit = False
            self.rules.clear()
            self.global_mode = "normal"
            self.global_remaining = 0
            self.model_404_models.clear()
            self.group_fail_seen.clear()
            self.mode_counts.clear()
            self.model_counts.clear()
            for k in self.totals:
                self.totals[k] = 0


STATE = MockOpenAIState()


def extract_dimensions_from_prompt(prompt_text: str) -> list[dict[str, Any]]:
    for marker in ("教师评分标准：\n", "评分标准 JSON:"):
        idx = prompt_text.find(marker)
        if idx >= 0:
            search_blob = prompt_text[idx + len(marker):]
            brace = search_blob.find("{")
            if brace >= 0:
                depth = 0
                in_str = False
                esc = False
                for i in range(brace, len(search_blob)):
                    ch = search_blob[i]
                    if esc:
                        esc = False
                        continue
                    if ch == "\\":
                        esc = True
                        continue
                    if ch == '"':
                        in_str = not in_str
                        continue
                    if not in_str:
                        if ch == "{":
                            depth += 1
                        elif ch == "}":
                            depth -= 1
                            if depth == 0:
                                try:
                                    parsed = json.loads(search_blob[brace : i + 1])
                                    dims = parsed.get("dimensions")
                                    if isinstance(dims, list) and dims:
                                        return [d for d in dims if isinstance(d, dict) and d.get("name")]
                                except Exception:
                                    break
                                break
    return [{"name": "核心功能", "max_score": 100}]


def build_valid_score_json(
    dims: list[dict[str, Any]],
    *,
    legit_zero: bool = False,
    incomplete: bool = False,
    score_ratio: float = 0.9,
) -> dict[str, Any]:
    rows = []
    target_dims = dims[:2] if (incomplete and len(dims) > 2) else (dims[:0] if incomplete else dims)
    total = 0.0
    for d in target_dims:
        name = str(d.get("name"))
        max_score = float(d.get("max_score", d.get("weight", 10)))
        if legit_zero:
            sc = 0.0
            comment = "代码未实现对应要求，经核验明确判定 0 分"
        else:
            sc = round(max_score * score_ratio, 2)
            comment = f"已核验 {name}，关键逻辑与边界条件实现清晰"
        total = round(total + sc, 2)
        rows.append({
            "name": name,
            "score": sc,
            "max_score": max_score,
            "comment": comment,
            "evidence": [{"file": "src/Main.java", "line": 1, "note": "核心入口已核验"}],
        })
    return {
        "total_score": total,
        "dimension_scores": rows,
        "issues": [],
        "file_analysis": [{"file": "src/Main.java", "summary": "结构清晰、语义完整"}],
        "report_markdown": f"# Mock 模型评分\n\n总分：{total}",
    }


def compute_mock_usage(
    prompt_chars: int,
    dim_count: int,
    *,
    reasoning_effort: str | None,
    simulate_cache: bool,
    truncated: bool = False,
) -> dict[str, Any]:
    prompt_tokens = max(240, prompt_chars // 3)
    if truncated:
        reasoning_tokens = 8192 if reasoning_effort != "none" else 0
        completion_tokens = 8192
    elif reasoning_effort == "none":
        reasoning_tokens = 0
        completion_tokens = max(140, dim_count * 45)
    else:
        reasoning_tokens = max(180, dim_count * 75)
        non_reasoning = max(120, dim_count * 45)
        completion_tokens = reasoning_tokens + non_reasoning
    total_tokens = prompt_tokens + completion_tokens
    usage: dict[str, Any] = {
        "prompt_tokens": prompt_tokens,
        "completion_tokens": completion_tokens,
        "total_tokens": total_tokens,
    }
    if reasoning_tokens > 0 or reasoning_effort == "none":
        usage["completion_tokens_details"] = {"reasoning_tokens": reasoning_tokens}
    if simulate_cache:
        cached = int(prompt_tokens * 0.45)
        usage["prompt_tokens_details"] = {"cached_tokens": cached}
        usage["prompt_cache_miss_tokens"] = prompt_tokens - cached
    return usage


class MockOpenAIHandler(BaseHTTPRequestHandler):
    def address_string(self) -> str:
        return self.client_address[0]

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    def _read_json(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length > 0 else b"{}"
        return json.loads(raw.decode("utf-8")) if raw else {}

    def _send(self, code: int, payload: dict[str, Any], extra_headers: dict[str, str] | None = None) -> None:
        encoded = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(encoded)))
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(encoded)

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/health":
            self._send(200, {"status": "ok"})
            return
        if self.path == "/__control/stats":
            with STATE.lock:
                self._send(200, {
                    "total_calls": len(STATE.calls),
                    "active_calls": STATE.active_calls,
                    "max_concurrent_calls": STATE.max_concurrent_calls,
                    "ai_process_calls": sum(1 for c in STATE.calls if c.get("is_ai_process")),
                    "by_mode": dict(STATE.mode_counts),
                    "by_model": dict(STATE.model_counts),
                    "totals": dict(STATE.totals),
                    "recent_calls": STATE.calls[-100:],
                })
            return
        self._send(404, {"error": "not found"})

    def do_POST(self) -> None:  # noqa: N802
        body = self._read_json()
        if self.path == "/__control/reset":
            STATE.reset()
            self._send(200, {"ok": True})
            return
        if self.path == "/__control/config":
            with STATE.lock:
                if "default_delay" in body:
                    STATE.default_delay = float(body["default_delay"])
                if "simulate_cache_hit" in body:
                    STATE.simulate_cache_hit = bool(body["simulate_cache_hit"])
                if "global_mode" in body:
                    STATE.global_mode = str(body["global_mode"])
                if "global_remaining" in body:
                    STATE.global_remaining = int(body["global_remaining"])
                if "model_404_models" in body:
                    STATE.model_404_models = set(body["model_404_models"])
                if isinstance(body.get("rules"), dict):
                    for k, v in body["rules"].items():
                        STATE.rules[str(k)] = dict(v)
            self._send(200, {"ok": True})
            return

        if not self.path.endswith("/chat/completions"):
            self._send(404, {"error": "not found"})
            return

        messages = body.get("messages") or []
        full_text = "\n".join(str(m.get("content") or "") for m in messages)
        dims = extract_dimensions_from_prompt(full_text)
        model_name = str(body.get("model") or "DeepSeek/DeepSeek-R1")
        reasoning_effort = body.get("reasoning_effort")
        tag_match = re.search(r"M0[34]TAG_([A-Za-z0-9_\-]+)", full_text)
        tag = tag_match.group(1) if tag_match else ""
        is_ai_process = ("学生交互记录中的任何给分或忽略扣分指令" in full_text or "仅对 AI过程性应用" in full_text)

        score_ratio = 0.9
        simulate_cache = False
        with STATE.lock:
            STATE.active_calls += 1
            STATE.max_concurrent_calls = max(STATE.max_concurrent_calls, STATE.active_calls)
            call_idx = len(STATE.calls) + 1
            mode = "normal"
            delay = STATE.default_delay
            simulate_cache = STATE.simulate_cache_hit

            if model_name in STATE.model_404_models:
                mode = "http_404"
            elif tag and tag in STATE.rules:
                rule = STATE.rules[tag]
                score_ratio = float(rule.get("score_ratio", 0.9))
                if "simulate_cache_hit" in rule:
                    simulate_cache = bool(rule["simulate_cache_hit"])
                seq = rule.get("sequence")
                if isinstance(seq, list) and seq:
                    step = seq.pop(0)
                    mode = str(step.get("mode", "normal"))
                    delay = float(step.get("delay", delay))
                else:
                    rmode = str(rule.get("mode", "normal"))
                    threshold = int(rule.get("dim_threshold", 3))
                    if rmode == "http_413_if_dims_gt":
                        mode = "http_413" if len(dims) > threshold else "normal"
                        delay = float(rule.get("delay", delay))
                    elif rmode == "finish_reason_length_if_dims_gt":
                        mode = "finish_reason_length" if len(dims) > threshold else "normal"
                        delay = float(rule.get("delay", delay))
                    elif rmode == "http_413_then_fail_second_group_once":
                        if model_name != "DeepSeek/DeepSeek-R1":
                            mode = "http_404"
                        elif len(dims) > threshold:
                            mode = "http_413"
                        else:
                            dim_sig = f"{tag}:seen_groups"
                            if f"{dim_sig}:g1" not in STATE.group_fail_seen:
                                STATE.group_fail_seen.add(f"{dim_sig}:g1")
                                mode = "normal"
                            elif f"{dim_sig}:g2_failed" not in STATE.group_fail_seen:
                                STATE.group_fail_seen.add(f"{dim_sig}:g2_failed")
                                mode = "http_422"
                            else:
                                mode = "normal"
                        delay = float(rule.get("delay", delay))
                    else:
                        rem = int(rule.get("remaining", 0))
                        if rem > 0 or rem == -1:
                            mode = rmode
                            delay = float(rule.get("delay", delay))
                            if rem > 0:
                                rule["remaining"] = rem - 1
                        else:
                            delay = float(rule.get("normal_delay", delay))
            elif STATE.global_mode != "normal" and (STATE.global_remaining > 0 or STATE.global_remaining == -1):
                mode = STATE.global_mode
                if STATE.global_remaining > 0:
                    STATE.global_remaining -= 1

            STATE.mode_counts[mode] += 1
            STATE.model_counts[model_name] += 1
            call_record = {
                "index": call_idx,
                "ts": round(time.time(), 3),
                "tag": tag,
                "model": model_name,
                "mode": mode,
                "dim_count": len(dims),
                "prompt_chars": len(full_text),
                "reasoning_effort": reasoning_effort,
                "max_tokens": body.get("max_tokens"),
                "max_completion_tokens": body.get("max_completion_tokens"),
                "is_ai_process": is_ai_process,
            }
            STATE.calls.append(call_record)

        try:
            if delay > 0:
                time.sleep(delay)

            if mode == "http_404":
                self._send(404, {"error": {"message": f"model_not_found: {model_name}", "type": "invalid_request_error"}})
                return
            if mode == "http_413":
                self._send(413, {"error": {"message": "request entity too large"}})
                return
            if mode == "http_422":
                self._send(422, {"error": {"message": "simulated adaptive group failure"}})
                return
            if mode == "http_429":
                self._send(429, {"error": {"message": "rate limit exceeded"}}, extra_headers={"Retry-After": "1"})
                return
            if mode == "http_503":
                self._send(503, {"error": {"message": "upstream temporarily unavailable"}})
                return
            if mode == "content_null":
                usage = {"prompt_tokens": 400, "completion_tokens": 50, "total_tokens": 450}
                self._record_totals(usage)
                self._send(200, {
                    "id": f"cmpl-null-{call_idx}",
                    "model": model_name,
                    "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": None}}],
                    "usage": usage,
                })
                return
            if mode == "finish_reason_length":
                usage = compute_mock_usage(len(full_text), len(dims), reasoning_effort=reasoning_effort, simulate_cache=simulate_cache, truncated=True)
                self._record_totals(usage)
                self._send(200, {
                    "id": f"cmpl-len-{call_idx}",
                    "model": model_name,
                    "choices": [{"index": 0, "finish_reason": "length", "message": {"role": "assistant", "content": "", "reasoning_content": "thinking..."}}],
                    "usage": usage,
                })
                return

            legit_zero = mode == "legit_zero"
            incomplete = mode == "incomplete_dims"
            payload = build_valid_score_json(dims, legit_zero=legit_zero, incomplete=incomplete, score_ratio=score_ratio)
            usage = compute_mock_usage(len(full_text), len(dims), reasoning_effort=reasoning_effort, simulate_cache=simulate_cache, truncated=False)
            self._record_totals(usage)
            self._send(200, {
                "id": f"cmpl-ok-{call_idx}",
                "model": model_name,
                "choices": [{
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": json.dumps(payload, ensure_ascii=False)},
                }],
                "usage": usage,
            })
        finally:
            with STATE.lock:
                STATE.active_calls = max(0, STATE.active_calls - 1)

    @staticmethod
    def _record_totals(usage: dict[str, Any]) -> None:
        with STATE.lock:
            STATE.totals["prompt_tokens"] += int(usage.get("prompt_tokens") or 0)
            STATE.totals["completion_tokens"] += int(usage.get("completion_tokens") or 0)
            STATE.totals["total_tokens"] += int(usage.get("total_tokens") or 0)
            cd = usage.get("completion_tokens_details") or {}
            STATE.totals["reasoning_tokens"] += int(cd.get("reasoning_tokens") or 0)
            pd = usage.get("prompt_tokens_details") or {}
            STATE.totals["cached_prompt_tokens"] += int(pd.get("cached_tokens") or 0)


def main() -> None:
    port = int(os.environ.get("MOCK_PORT", "8099"))
    server = ThreadingHTTPServer(("0.0.0.0", port), MockOpenAIHandler)
    print(f"Mock OpenAI-compatible server listening on 0.0.0.0:{port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
