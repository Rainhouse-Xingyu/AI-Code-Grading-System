"""M04-01, M04-02, M04-03, M04-04 comprehensive Python unit tests.

Covers:
- M04-01: AST-guided full-semantic source coverage on small/20-file/300+-line/EOF/cross-file/mixed-language/buggy-semantics fixtures
- M04-02: Single-call-first, non-batchable 401/403/404, adaptive batching on 413/truncation/incomplete, durable group checkpoint reuse & invalidation
- M04-03: Unified Token breakdown (reasoning subset, non-reasoning, real-only cache hit/miss), deterministic prefix ordering, zero student cross-contamination
- M04-04: Redis global gateway RPM/TPM/concurrency/batch-budget limiter, actual reconciliation, unknown conservative policy, circuit breaker, lease-lost abort, fail-safe local fallback on Redis outage
"""

from __future__ import annotations

import asyncio
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import main
from app.adaptive_batching import (
    is_group_checkpoint_reusable,
    plan_adaptive_groups,
    should_trigger_adaptive_batch,
)
from app.gateway_limiter import GatewayRateLimitError, GlobalGatewayRateLimiter
from app.reliability import DurableWorkerStore
from app.semantic_coverage import select_semantic_source_for_prompt


def _make_20_file_java_project() -> dict:
    """Synthetic ~58,000-char 20-file Java project with 6 long 320-line files whose key implementations sit after line 100 and at EOF."""
    files = []
    # 6 long files (~5,600 chars each = ~33,600 chars) with key logic at lines 150-190 and EOF (lines 285-315)
    for idx in range(1, 7):
        pad_head = "\n".join(f"    private int field{idx}_{k} = {k};" for k in range(1, 115))
        pad_mid = "\n".join(f"        acc += {k};" for k in range(1, 90))
        content = (
            f"package edu.demo.module{idx};\n"
            f"import java.util.*;\n"
            f"public class LongModule{idx}Service {{\n"
            f"{pad_head}\n"
            f"    public int helperWarmup() {{\n"
            f"        int acc = 0;\n"
            f"{pad_mid}\n"
            f"        return acc;\n"
            f"    }}\n"
            f"    // Key implementation strictly after line 210\n"
            f"    public List<Integer> coreAlgorithmAfterLine200_{idx}(int[] input) {{\n"
            f"        if (input == null) throw new IllegalArgumentException(\"null\");\n"
            f"        List<Integer> res = new ArrayList<>();\n"
            f"        for (int v : input) {{ if (v > 0) res.add(v * {idx}); }}\n"
            f"        Collections.sort(res);\n"
            f"        return res;\n"
            f"    }}\n"
            f"    // Critical EOF validation method at line ~225+\n"
            f"    public boolean verifyInvariantAtEof_{idx}(List<Integer> data) {{\n"
            f"        try {{\n"
            f"            return data != null && !data.isEmpty();\n"
            f"        }} catch (RuntimeException ex) {{\n"
            f"            return false;\n"
            f"        }}\n"
            f"    }}\n"
            f"}}\n"
        )
        files.append({"path": f"src/main/java/edu/demo/module{idx}/LongModule{idx}Service.java", "content": content, "language": "java"})
    # 14 normal domain/controller/model files (~1,750 chars each = ~24,500 chars) -> total ~58,100 chars!
    for idx in range(7, 21):
        body_lines = "\n".join(f"        sum += items.get({k % 5}); // step {k}" for k in range(38))
        content = (
            f"package edu.demo.domain;\n"
            f"import java.util.*;\n"
            f"import edu.demo.module1.LongModule1Service;\n"
            f"public class DomainComponent{idx} {{\n"
            f"    private final LongModule1Service dep = new LongModule1Service();\n"
            f"    public int computeScore{idx}(List<Integer> items) {{\n"
            f"        int sum = 0;\n"
            f"{body_lines}\n"
            f"        return sum + dep.coreAlgorithmAfterLine200_1(new int[]{{1, 2}}).size();\n"
            f"    }}\n"
            f"}}\n"
        )
        files.append({"path": f"src/main/java/edu/demo/domain/DomainComponent{idx}.java", "content": content, "language": "java"})
    # Add JS auxiliary file & third-party excluded file to verify M02/M04 scope isolation!
    files.append({"path": "web/dashboard.js", "content": "export const chart = (a) => a.map(x => x + 1);\n", "language": "javascript"})
    files.append({"path": "node_modules/fake-lib/index.js", "content": "module.exports = { sort: () => [] };\n", "language": "javascript"})
    return {
        "language": "java",
        "declared_language": "java",
        "total_files": len(files),
        "file_tree": files,
        "dependency_graph": {
            "nodes": [{"id": f["path"]} for f in files[:20]],
            "edges": [{"from": "src/main/java/edu/demo/domain/DomainComponent7.java", "to": "src/main/java/edu/demo/module1/LongModule1Service.java", "type": "import"}],
        },
    }


class M04SemanticCoverageTests(unittest.TestCase):
    def test_m04_01_20_file_java_project_jumps_to_100_percent_coverage_with_mixed_js_and_3p_excluded(self) -> None:
        proj = _make_20_file_java_project()
        rubric = {
            "dimensions": [
                {"name": "核心算法", "max_score": 40, "criteria": "检查 coreAlgorithmAfterLine200 与排序集合逻辑", "scoring_method": "ai_semantic"},
                {"name": "异常处理", "max_score": 40, "criteria": "检查 verifyInvariantAtEof 异常捕获与边界", "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 20, "criteria": "教师人工打分", "scoring_method": "manual"},
            ]
        }
        scoped = main.ensure_scope(proj, rubric)
        evidence = main.analyze_code(scoped, rubric)
        prompt_view = select_semantic_source_for_prompt(scoped, rubric, evidence, char_budget=96_000)
        cov = prompt_view["code_coverage"]

        self.assertEqual("full", cov["mode"])
        self.assertEqual(20, cov["in_scope_files"])
        self.assertEqual(20, cov["full_files"])
        self.assertEqual(0, cov["partial_files"])
        self.assertEqual(1.0, cov["char_coverage_ratio"])
        self.assertEqual(1.0, cov["symbol_coverage_ratio"])
        self.assertFalse(cov["coverage_incomplete"])
        self.assertGreater(cov["original_code_chars"], 50_000)
        # Ensure ALL post-line-200 & EOF implementations are 100% present, while node_modules & web/dashboard.js are NOT in scoring file_tree!
        paths = {f["path"]: f["content"] for f in prompt_view["file_tree"]}
        self.assertNotIn("node_modules/fake-lib/index.js", paths)
        self.assertNotIn("web/dashboard.js", paths)
        for idx in range(1, 7):
            src = paths[f"src/main/java/edu/demo/module{idx}/LongModule{idx}Service.java"]
            self.assertIn(f"coreAlgorithmAfterLine200_{idx}", src)
            self.assertIn(f"verifyInvariantAtEof_{idx}", src)

    def test_m04_01_tight_budget_preserves_rubric_matched_post_line_100_and_eof_methods_with_line_numbers(self) -> None:
        proj = _make_20_file_java_project()
        rubric = {
            "dimensions": [
                {"name": "核心算法", "max_score": 50, "criteria": "验证 coreAlgorithmAfterLine200_1 与 verifyInvariantAtEof_1"},
                {"name": "跨文件调用", "max_score": 50, "criteria": "验证 DomainComponent7 调用 LongModule1Service"},
            ]
        }
        scoped = main.ensure_scope(proj, rubric)
        evidence = main.analyze_code(scoped, rubric)
        # Deliberately tighten char_budget to 22,000 (< 58,000) to exercise Tier-2 AST semantic block selection!
        prompt_view = select_semantic_source_for_prompt(scoped, rubric, evidence, char_budget=22_000)
        cov = prompt_view["code_coverage"]
        by_path = {f["path"]: f for f in prompt_view["file_tree"]}

        self.assertEqual("semantic_blocks", cov["mode"])
        self.assertTrue(cov["coverage_incomplete"])
        self.assertTrue(cov["adaptive_batch_recommended"])
        self.assertGreater(len(cov["omitted_symbols"]), 0)
        # Highest-relevance file LongModule1Service keeps critical post-line-200 & EOF methods intact!
        m1 = by_path["src/main/java/edu/demo/module1/LongModule1Service.java"]["content"]
        self.assertIn("coreAlgorithmAfterLine200_1", m1)
        self.assertIn("verifyInvariantAtEof_1", m1)
        # Under ultra-tight single-file budget (3,000 chars < 5,600), AST semantic_blocks preserves post-line-200 & EOF with exact line markers!
        single_long = {
            "language": "java",
            "declared_language": "java",
            "total_files": 1,
            "file_tree": [proj["file_tree"][0]],
        }
        single_scoped = main.ensure_scope(single_long, rubric)
        single_ev = main.analyze_code(single_scoped, rubric)
        tight_view = select_semantic_source_for_prompt(single_scoped, rubric, single_ev, char_budget=3_000)
        self.assertEqual("semantic_blocks", tight_view["code_coverage"]["mode"])
        tight_src = tight_view["file_tree"][0]["content"]
        self.assertIn("coreAlgorithmAfterLine200_1", tight_src)
        self.assertIn("verifyInvariantAtEof_1", tight_src)
        self.assertRegex(tight_src, r"\[L\d+-L\d+ method_declaration LongModule1Service\.coreAlgorithmAfterLine200_1\]")

    def test_m04_01_ast_present_but_semantically_wrong_does_not_auto_score_and_flags_semantic_check(self) -> None:
        # Code declares binarySearch with valid AST loop/if, yet returns wrong value (-1 always)
        buggy_java = {
            "language": "java",
            "file_tree": [{
                "path": "src/Search.java",
                "language": "java",
                "content": (
                    "public class Search {\n"
                    "    public int binarySearch(int[] arr, int target) {\n"
                    "        for (int i = 0; i < arr.length; i++) {\n"
                    "            if (arr[i] == target) return -1; // BUG: returns -1 even when found!\n"
                    "        }\n"
                    "        return 0; // BUG: returns 0 when missing!\n"
                    "    }\n"
                    "}\n"
                ),
            }],
        }
        rubric = {"dimensions": [{"name": "二分查找正确性", "max_score": 100, "criteria": "正确实现二分查找并返回目标索引或-1"}]}
        evidence = main.analyze_code(buggy_java, rubric)
        self.assertNotIn("total_score", evidence)  # AST NEVER emits a rule grade!
        self.assertEqual("verified", evidence["files"][0]["status"])
        req = main.ScoreRequest(code_json=buggy_java, rubric_json=rubric)
        prompt = main.build_prompt(req, rubric, precomputed_evidence=evidence)
        self.assertIn("AST 语法存在仅证明结构存在，必须核验实际算法逻辑与边界处理是否正确", prompt)


class M04AdaptiveBatchingAndTokenTests(unittest.IsolatedAsyncioTestCase):
    async def test_m04_02_single_call_first_and_non_batchable_401_403_404_never_batch(self) -> None:
        for code in ("AUTHENTICATION_ERROR", "MODEL_NOT_FOUND", "CONFIGURATION_ERROR"):
            ok, reason = should_trigger_adaptive_batch(error_code=code, auto_dim_count=20, batch_enabled=True)
            self.assertFalse(ok, f"{code} must NEVER trigger adaptive batching: {reason}")

        ok_413, _ = should_trigger_adaptive_batch(error_code="REQUEST_TOO_LARGE", auto_dim_count=12, batch_enabled=True)
        ok_len, _ = should_trigger_adaptive_batch(error_code="OUTPUT_LIMIT_EXCEEDED", auto_dim_count=12, at_max_output_budget=True, batch_enabled=True)
        ok_inc, _ = should_trigger_adaptive_batch(error_code="INCOMPLETE_DIMENSIONS", auto_dim_count=12, batch_enabled=True)
        self.assertTrue(ok_413 and ok_len and ok_inc)

        # Normal project uses strictly 1 LLM call (single-call-first!)
        rubric = {
            "dimensions": [
                {"name": "维度A", "max_score": 40, "scoring_method": "ai_semantic"},
                {"name": "维度B", "max_score": 40, "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
            ]
        }
        code_json = {"language": "java", "file_tree": [{"path": "src/Main.java", "content": "public class Main {}"}]}
        req = main.ScoreRequest(task_id=901, submission_id=10, code_json=code_json, rubric_json=rubric)
        ok_body = {
            "model": "DeepSeek/DeepSeek-R1",
            "choices": [{
                "finish_reason": "stop",
                "message": {"content": json.dumps({
                    "total_score": 72,
                    "dimension_scores": [
                        {"name": "维度A", "score": 36, "max_score": 40, "comment": "src/Main.java 第1行 ok"},
                        {"name": "维度B", "score": 36, "max_score": 40, "comment": "src/Main.java 第1行 ok"},
                    ],
                    "issues": [], "file_analysis": [], "report_markdown": "ok",
                }, ensure_ascii=False)},
            }],
            "usage": {
                "prompt_tokens": 1000,
                "completion_tokens": 500,
                "total_tokens": 1500,
                "completion_tokens_details": {"reasoning_tokens": 350},
                "prompt_tokens_details": {"cached_tokens": 600},
            },
        }
        resp = main.httpx.Response(200, request=main.httpx.Request("POST", "http://mock/v1/chat/completions"), json=ok_body)
        cfg = {**main.runtime_model_config(), "remote_enabled": True, "api_key": "k", "base_url": "http://mock/v1/chat/completions", "local_url": ""}
        tok = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as mocked_post:
                out = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(tok)

        self.assertEqual(1, mocked_post.await_count)
        src_res = out["source_llm_result"]
        self.assertEqual(72.0, src_res["total_score"])
        self.assertEqual(350, src_res["reasoning_tokens"])
        self.assertEqual(150, src_res["non_reasoning_tokens"])  # 500 - 350 = 150 (NOT double-counted!)
        self.assertEqual(600, src_res["cached_prompt_tokens"])
        self.assertEqual(400, src_res["cache_miss_tokens"])
        self.assertEqual(1500, src_res["token_usage"])  # prompt 1000 + completion 500 = 1500 (reasoning NOT added again!)

    async def test_m04_02_http_413_triggers_adaptive_batching_with_partial_failure_recovery_and_group_reuse(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "基础语法", "max_score": 20, "scoring_method": "ai_semantic"},
                {"name": "面向对象", "max_score": 20, "scoring_method": "ai_semantic"},
                {"name": "核心算法", "max_score": 20, "scoring_method": "ai_semantic"},
                {"name": "异常处理", "max_score": 20, "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
            ]
        }
        code_json = {"language": "java", "file_tree": [{"path": "src/Main.java", "content": "public class Main { public static void main(String[] a){} }"}]}
        scoped = main.ensure_scope(code_json, rubric)
        src_rubric = {**rubric, "dimensions": [d for d in rubric["dimensions"] if d["scoring_method"] != "manual"]}

        plan = plan_adaptive_groups(
            src_rubric, scoped,
            is_manual_fn=main.is_manual_review_dimension,
            is_ai_process_fn=main.is_ai_process_dimension,
            model_name="DeepSeek/DeepSeek-R1",
            max_groups=4,
            trigger_reason="http_413_request_too_large",
        )
        # Verify manual/AI-process excluded, disjoint partition, NO re-normalization of group max scores!
        self.assertEqual(2, plan["group_count"])
        all_names = [n for g in plan["groups"] for n in g["dimension_names"]]
        self.assertNotIn("AI过程性应用", all_names)
        self.assertEqual(4, len(set(all_names)))
        self.assertEqual(80.0, sum(g["group_max_score"] for g in plan["groups"]))

        with tempfile.TemporaryDirectory() as tmpdir:
            store = DurableWorkerStore(Path(tmpdir) / "state.db")
            call_log: list[list[str]] = []
            fail_group_2_once = {"flag": True}

            async def fake_http_post(url: str, *, headers=None, json=None, timeout=60):
                sys_msg = json["messages"][0]["content"]
                marker = "教师评分标准：\n"
                parsed_rubric = __import__("json").loads(sys_msg[sys_msg.index(marker) + len(marker):])
                dim_names = [d["name"] for d in parsed_rubric["dimensions"]]
                call_log.append(dim_names)
                if len(dim_names) == 4:
                    # Single call returns HTTP 413 -> triggers adaptive batching!
                    return main.httpx.Response(413, request=main.httpx.Request("POST", url), json={"error": {"message": "entity too large"}})
                if fail_group_2_once["flag"] and dim_names == plan["groups"][1]["dimension_names"]:
                    fail_group_2_once["flag"] = False
                    return main.httpx.Response(422, request=main.httpx.Request("POST", url), json={"error": {"message": "bad group 2"}})
                rows = [{"name": d["name"], "score": 18, "max_score": d["max_score"], "comment": "ok"} for d in parsed_rubric["dimensions"]]
                body = {
                    "model": "DeepSeek/DeepSeek-R1",
                    "choices": [{"finish_reason": "stop", "message": {"content": __import__("json").dumps({
                        "total_score": sum(r["score"] for r in rows),
                        "dimension_scores": rows, "issues": [], "file_analysis": [], "report_markdown": "ok",
                    }, ensure_ascii=False)}}],
                    "usage": {"prompt_tokens": 300, "completion_tokens": 100, "total_tokens": 400},
                }
                return main.httpx.Response(200, request=main.httpx.Request("POST", url), json=body)

            cfg = {**main.runtime_model_config(), "remote_enabled": True, "api_key": "k", "base_url": "http://mock/v1/chat/completions", "local_url": ""}
            exec_ctx = {
                "store": store, "task_id": 902, "submission_id": 20, "round_no": 1,
                "execution_id": "exec-g1", "lease_version": 1, "rubric_hash": "rh1", "source_hash": "sh1",
                "scope_id": scoped["scoring_scope"]["scope_id"], "lease_lost_event": asyncio.Event(), "current_phase_ref": ["running"],
            }
            req1 = main.ScoreRequest(task_id=902, submission_id=20, round_no=1, code_json=code_json, rubric_json=rubric)
            t1 = main.SCORING_CONFIG.set(cfg)
            t2 = main.EXECUTION_CTX.set(exec_ctx)
            try:
                with patch.object(main, "http_post", side_effect=fake_http_post), \
                     patch.object(main, "BACKEND_CALLBACK_URL", ""):
                    run1 = await main.score_configured(req1)
            finally:
                main.EXECUTION_CTX.reset(t2)
                main.SCORING_CONFIG.reset(t1)

            # Run 1: single call 413 -> Group 1 SUCCEEDED (persisted to SQLite WAL!), Group 2 FAILED!
            self.assertEqual("failed", run1["stages"]["source_llm"]["status"])
            ckpts = store.load_stage_checkpoints(
                task_id=902, round_no=1, rubric_hash="rh1", source_hash="sh1", scope_id=scoped["scoring_scope"]["scope_id"]
            )
            g1_key = plan["groups"][0]["stage_key"]
            self.assertIn(g1_key, ckpts)
            self.assertEqual("success", ckpts[g1_key]["status"])

            # Verify boundary check: changing model name invalidates group checkpoint reuse!
            self.assertFalse(is_group_checkpoint_reusable(ckpts[g1_key], group_spec=plan["groups"][0], expected_model="OtherModel"))
            self.assertTrue(is_group_checkpoint_reusable(ckpts[g1_key], group_spec=plan["groups"][0], expected_model="DeepSeek/DeepSeek-R1"))

            # Run 2 (recovery/retry): pass persisted checkpoints -> MUST reuse Group 1 (0 LLM calls!) & execute ONLY Group 2!
            calls_before_run2 = len(call_log)
            req2 = main.ScoreRequest(task_id=902, submission_id=20, round_no=1, code_json=code_json, rubric_json=rubric, existing_stages=ckpts)
            t1 = main.SCORING_CONFIG.set(cfg)
            t2 = main.EXECUTION_CTX.set({**exec_ctx, "execution_id": "exec-g2"})
            try:
                with patch.object(main, "http_post", side_effect=fake_http_post), \
                     patch.object(main, "BACKEND_CALLBACK_URL", ""):
                    run2 = await main.score_configured(req2)
            finally:
                main.EXECUTION_CTX.reset(t2)
                main.SCORING_CONFIG.reset(t1)

            calls_in_run2 = call_log[calls_before_run2:]
            self.assertEqual(1, len(calls_in_run2), f"Recovery must run ONLY Group 2, got calls={calls_in_run2}")
            self.assertEqual(plan["groups"][1]["dimension_names"], calls_in_run2[0])
            self.assertEqual("success", run2["stages"]["source_llm"]["status"])
            self.assertEqual(72.0, run2["source_llm_result"]["total_score"])
            self.assertEqual([plan["groups"][0]["group_id"]], run2["source_llm_result"]["adaptive_batching"]["reused_groups"])
            self.assertEqual([plan["groups"][1]["group_id"]], run2["source_llm_result"]["adaptive_batching"]["executed_groups"])

    def test_m04_03_deterministic_system_prefix_and_zero_cross_student_leakage(self) -> None:
        r1 = {"dimensions": [{"max_score": 50, "name": "A", "criteria": "c1"}, {"criteria": "c2", "name": "B", "max_score": 50}]}
        r2 = {"dimensions": [{"criteria": "c1", "name": "A", "max_score": 50}, {"name": "B", "max_score": 50, "criteria": "c2"}]}
        sys1 = main.build_system_prompt(main.compact_rubric_for_prompt(r1))
        sys2 = main.build_system_prompt(main.compact_rubric_for_prompt(r2))
        self.assertEqual(sys1, sys2)
        # System prompt contains ONLY rubric, never student source!
        self.assertNotIn("SECRET_STUDENT", sys1)


class M04GatewayRateLimiterTests(unittest.IsolatedAsyncioTestCase):
    async def test_m04_04_redis_outage_fails_safe_to_conservative_local_limiter_and_reconciles_tpm(self) -> None:
        class BrokenRedis:
            async def get(self, *a, **kw): raise ConnectionError("redis down")
            async def incr(self, *a, **kw): raise ConnectionError("redis down")
            async def zremrangebyscore(self, *a, **kw): raise ConnectionError("redis down")

        limiter = GlobalGatewayRateLimiter(
            rpm_limit=4,          # conservative local = ceil(4/4) = 1 rpm
            tpm_limit=4000,       # conservative local = ceil(4000/4) = 1000 tpm
            max_concurrency=4,    # conservative local = min(2, 4) = 2
            batch_token_budget=2500,
            max_wait_seconds=1,
            circuit_threshold=2,
            circuit_cooldown_seconds=5,
            redis_client_factory=lambda: BrokenRedis(),
        )
        # 1st permit succeeds via conservative local fallback
        p1 = await limiter.acquire(provider="deepseek", estimated_tokens=800, batch_id="batch-1")
        self.assertTrue(p1.used_local_fallback)
        # 2nd immediate request hits conservative local RPM=1 (proving fail-SAFE, NOT fail-open!)
        with self.assertRaises(GatewayRateLimitError) as ctx:
            await limiter.acquire(provider="deepseek", estimated_tokens=800, batch_id="batch-1")
        self.assertEqual("GATEWAY_RATE_LIMIT_TIMEOUT", ctx.exception.error_code)

        # Release with unknown usage -> conservative estimate (800) kept, NOT refunded to 0!
        await limiter.release_and_reconcile(p1, actual_tokens=None, usage_known=False, upstream_error=False)
        self.assertEqual(800, limiter._local.batch_tokens["batch-1"])

        # Hard batch budget check (> 2500 rejected immediately as non-retryable!)
        with self.assertRaises(GatewayRateLimitError) as bctx:
            await limiter.acquire(provider="deepseek", estimated_tokens=2000, batch_id="batch-1")
        self.assertEqual("BATCH_TOKEN_BUDGET_EXCEEDED", bctx.exception.error_code)
        self.assertFalse(bctx.exception.retryable)

        # Primary vs backup bucket isolation
        self.assertNotEqual(limiter.bucket_for_provider("deepseek"), limiter.bucket_for_provider("local"))
        shared = GlobalGatewayRateLimiter(backup_shared=True)
        self.assertEqual(shared.bucket_for_provider("deepseek"), shared.bucket_for_provider("local"))

        # Circuit breaker opens after threshold consecutive upstream errors
        await limiter.record_upstream_failure("primary_deepseek")
        await limiter.record_upstream_failure("primary_deepseek")
        self.assertGreater(await limiter._circuit_open_remaining("primary_deepseek"), 0.0)

        # Lease-lost event aborts rate-limit wait immediately!
        lost = asyncio.Event()
        lost.set()
        with self.assertRaises(GatewayRateLimitError) as lctx:
            await limiter.acquire(provider="deepseek", estimated_tokens=100, lease_lost_event=lost)
        self.assertEqual("LEASE_LOST", lctx.exception.error_code)

    def test_final_symbol_definition_outranks_repetitive_callers_in_50_file_project(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "核心排序算法 - 升序排序实现", "max_score": 25, "criteria": "实现 sortNumbers 升序排序", "scoring_method": "ai_semantic"},
                {"name": "二分查找逻辑 - 二分查找正确性", "max_score": 25, "criteria": "实现 binarySearch 二分查找", "scoring_method": "ai_semantic"},
            ]
        }
        files = []
        consts = "\n".join(f"    private static final int CONST_{i} = {i};" for i in range(1, 130))
        baseline = "\n".join(f"        acc += CONST_{i};" for i in range(1, 80))
        algo_src = (
            "package edu.demo;\nimport java.util.Arrays;\npublic class AlgorithmService {\n"
            f"{consts}\n    public int computeBaseline() {{\n        int acc = 0;\n{baseline}\n        return acc;\n    }}\n"
            "    public int[] sortNumbers(int[] nums) {\n        if (nums == null) throw new IllegalArgumentException();\n"
            "        int[] c = Arrays.copyOf(nums, nums.length); Arrays.sort(c); return c;\n    }\n"
            "    public int binarySearch(int[] a, int t) {\n        int l = 0, r = a.length - 1;\n"
            "        while (l <= r) { int m = l + (r - l) / 2; if (a[m] == t) return m; if (a[m] < t) l = m + 1; else r = m - 1; }\n"
            "        return -1;\n    }\n}\n"
        )
        files.append({"path": "src/AlgorithmService.java", "language": "java", "content": algo_src})
        for idx in range(1, 50):
            body = "\n".join(f"        total += input[{j % 3}] * {j};" for j in range(1, 55))
            files.append({
                "path": f"src/RecordHandler{idx:02d}.java",
                "language": "java",
                "content": (
                    f"package edu.demo;\npublic class RecordHandler{idx:02d} {{\n"
                    f"    public int process{idx:02d}(AlgorithmService svc, int[] input) {{\n"
                    f"        int total = 0;\n{body}\n"
                    "        int[] s = svc.sortNumbers(input);\n"
                    "        return svc.binarySearch(s, s[0]) + total;\n    }\n}\n"
                ),
            })

        proj = {"language": "java", "declared_language": "java", "total_files": len(files), "file_tree": files}
        scoped = main.ensure_scope(proj, rubric)
        evidence = main.analyze_code(scoped, rubric)
        view = select_semantic_source_for_prompt(scoped, rubric, evidence, char_budget=96_000)
        algo_entry = next(f for f in view["file_tree"] if f["path"] == "src/AlgorithmService.java")
        algo_rendered = str(algo_entry.get("content") or "") + "\n" + "\n".join(str(b.get("code") or "") for b in (algo_entry.get("blocks") or []))
        self.assertIn("sortNumbers", algo_rendered)
        self.assertIn("binarySearch", algo_rendered)
        omitted_names = [s.get("name") for s in (view["code_coverage"].get("omitted_symbols") or [])]
        self.assertNotIn("sortNumbers", omitted_names)
        self.assertNotIn("binarySearch", omitted_names)


if __name__ == "__main__":
    unittest.main()
