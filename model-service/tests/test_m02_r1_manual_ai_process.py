import json
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import main
from app.scoring_scope import ensure_scope


def make_http_response(status_code: int, body: dict) -> httpx.Response:
    req = httpx.Request("POST", "https://mock-llm.invalid/v1/chat/completions")
    return httpx.Response(status_code=status_code, json=body, request=req)


def mock_source_ok(dims: list[dict], model: str = "DeepSeek-R1", tokens: int = 900) -> httpx.Response:
    total = round(sum(float(d["score"]) for d in dims), 2)
    return make_http_response(200, {
        "model": model,
        "choices": [{
            "finish_reason": "stop",
            "message": {
                "content": json.dumps({
                    "total_score": total,
                    "dimension_scores": dims,
                    "issues": [{"severity": "suggestion", "file": "src/Main.java", "line": 1, "description": "结构清晰"}],
                    "file_analysis": [{"file": "src/Main.java", "summary": "入口类", "risk": "无"}],
                    "report_markdown": f"自动评分 {total}",
                }, ensure_ascii=False)
            },
        }],
        "usage": {"prompt_tokens": int(tokens * 0.7), "completion_tokens": int(tokens * 0.3), "total_tokens": tokens},
    })


def cfg(**overrides) -> dict:
    base = {
        "provider": "deepseek",
        "model": "DeepSeek-R1",
        "remote_enabled": True,
        "api_key": "sk-test-m02r1",
        "base_url": "https://primary.invalid/v1",
        "local_url": "",
        "local_key": "",
        "local_model": "Qwen2.5-Coder-7B-Instruct",
        "remote_timeout": 30,
        "local_timeout": 30,
        "output_token_param": "max_tokens",
        "max_tokens": 8192,
        "max_tokens_limit": 16384,
        "local_output_token_param": "max_tokens",
        "local_max_tokens": 4096,
        "local_max_tokens_limit": 8192,
        "max_task_requests": 8,
        "max_task_duration_seconds": 300,
    }
    base.update(overrides)
    return base


def make_req(rubric: dict, ai_process: dict | None = None, file_tree: list[dict] | None = None, target_stages=None) -> main.ScoreRequest:
    files = file_tree or [{"path": "src/Main.java", "content": "public class Main { public static void main(String[] args) { int x = 1; } }\n"}]
    code = ensure_scope({
        "declared_language": "java",
        "file_tree": files,
        "ai_process": ai_process or {"submitted": False, "total_json_files": 0, "valid_json_files": 0, "message_count": 0, "files": []},
    }, rubric)
    return main.ScoreRequest(task_id=1201, submission_id=201, round_no=1, code_json=code, rubric_json=rubric, target_stages=target_stages)


class M02R1ManualAiProcessTests(unittest.IsolatedAsyncioTestCase):
    async def test_r01_auto_80_manual_20_models_only_auto_and_zero_ai_process_calls(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "核心功能", "max_score": 50, "scoring_method": "ai_semantic", "criteria": "Java 功能"},
                {"name": "代码质量", "max_score": 30, "scoring_method": "ai_semantic", "criteria": "代码规范"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual", "criteria": "AI 协作记录"},
            ],
            "assignment_context": {"language": "java", "title": "Java OOP"},
        }
        ai_process = {
            "submitted": True, "total_json_files": 1, "valid_json_files": 1, "message_count": 6,
            "files": [{"path": "chat.json", "valid_json": True, "message_count": 6}],
        }
        req = make_req(rubric, ai_process=ai_process)
        resp = mock_source_ok([
            {"name": "核心功能", "score": 45, "max_score": 50, "comment": "ok"},
            {"name": "代码质量", "score": 27, "max_score": 30, "comment": "ok"},
        ])
        token = main.SCORING_CONFIG.set(cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        sent_body = json.dumps(call.await_args_list[0].kwargs["json"], ensure_ascii=False)
        self.assertNotIn("AI过程性应用", sent_body)
        self.assertNotIn("chat.json", sent_body)
        self.assertEqual(0, len([u for u in res["call_usages"] if u["stage"] == "ai_process"]))
        self.assertEqual(72.0, res["auto_score"])
        self.assertEqual(80.0, res["auto_max_score"])
        self.assertIsNone(res["manual_score"])
        self.assertEqual(20.0, res["manual_max_score"])
        self.assertIsNone(res["total_score"])
        self.assertEqual("pending", res["manual_review_status"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertEqual("valid", res["ai_process_result"]["interaction_reference"]["status"])

    async def test_r02_and_r03_dynamic_90_10_and_multiple_manual_dimensions(self) -> None:
        rubric_90_10 = {
            "dimensions": [
                {"name": "核心功能", "max_score": 90, "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 10, "scoring_method": "manual"},
            ],
            "assignment_context": {"language": "java"},
        }
        st90 = main.split_scoring_rubric({"request": make_req(rubric_90_10)})
        self.assertEqual(90.0, float(st90["auto_max_score"]))
        self.assertEqual(10.0, float(st90["manual_max_score"]))
        self.assertEqual(["核心功能"], [d["name"] for d in st90["source_rubric"]["dimensions"]])
        self.assertEqual(["AI过程性应用"], [d["name"] for d in st90["manual_dimensions"]])

        rubric_multi = {
            "dimensions": [
                {"name": "核心功能", "max_score": 65, "scoring_method": "ai_semantic"},
                {"name": "系统交互性", "max_score": 15, "scoring_method": "manual"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
            ],
            "assignment_context": {"language": "java"},
        }
        st_m = main.split_scoring_rubric({"request": make_req(rubric_multi)})
        self.assertEqual(65.0, float(st_m["auto_max_score"]))
        self.assertEqual(35.0, float(st_m["manual_max_score"]))
        self.assertEqual(["核心功能"], [d["name"] for d in st_m["source_rubric"]["dimensions"]])
        self.assertEqual({"系统交互性", "AI过程性应用"}, {d["name"] for d in st_m["manual_dimensions"]})

    async def test_r04_without_ai_process_dimension_auto_scores_normally(self) -> None:
        rubric = {
            "dimensions": [{"name": "核心功能", "max_score": 100, "scoring_method": "ai_semantic"}],
            "assignment_context": {"language": "java"},
        }
        req = make_req(rubric)
        resp = mock_source_ok([{"name": "核心功能", "score": 88, "max_score": 100, "comment": "ok"}])
        token = main.SCORING_CONFIG.set(cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual(88.0, res["total_score"])
        self.assertEqual(88.0, res["auto_score"])
        self.assertEqual(100.0, res["auto_max_score"])
        self.assertEqual(0.0, res["manual_max_score"])
        self.assertEqual("not_required", res["manual_review_status"])

    async def test_r05_all_manual_rubric_never_calls_model(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "AI过程性应用", "max_score": 60, "scoring_method": "manual"},
                {"name": "系统交互性", "max_score": 40, "scoring_method": "manual"},
            ],
            "assignment_context": {"language": "java"},
        }
        req = make_req(rubric)
        token = main.SCORING_CONFIG.set(cfg(local_url="http://backup.invalid/v1"))
        try:
            with patch.object(main, "http_post", new=AsyncMock()) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(0, call.await_count)
        self.assertEqual("skipped", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertEqual(0.0, res["auto_max_score"])
        self.assertEqual(100.0, res["manual_max_score"])
        self.assertIsNone(res["total_score"])
        self.assertEqual("pending", res["manual_review_status"])

    async def test_r09_and_r10_not_submitted_and_corrupted_ai_interaction_do_not_block_source(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "核心功能", "max_score": 80, "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
            ],
            "assignment_context": {"language": "java"},
        }
        for label, ai_proc, expected_status in [
            ("R09_not_submitted", {"parser_version": 2, "submitted": False, "total_json_files": 0, "valid_json_files": 0, "message_count": 0, "files": []}, "not_submitted"),
            ("R10_corrupted", {"submitted": True, "total_json_files": 1, "valid_json_files": 0, "message_count": 0, "files": [{"path": "bad.json", "valid_json": False}]}, "corrupted"),
        ]:
            with self.subTest(label=label):
                req = make_req(rubric, ai_process=ai_proc)
                resp = mock_source_ok([{"name": "核心功能", "score": 70, "max_score": 80, "comment": "ok"}])
                token = main.SCORING_CONFIG.set(cfg())
                try:
                    with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as call:
                        res = await main.score_configured(req)
                finally:
                    main.SCORING_CONFIG.reset(token)
                self.assertEqual(1, call.await_count)
                self.assertEqual("success", res["stage_statuses"]["source_llm"])
                self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
                self.assertEqual(expected_status, res["ai_process_result"]["interaction_reference"]["status"])
                self.assertIsNone(res["ai_process_result"]["total_score"])
                self.assertIsNone(res["total_score"])

    async def test_r11_r12_and_hard_guard_primary_failure_and_backup_zero_ai_process_calls(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "核心功能", "max_score": 80, "scoring_method": "ai_semantic"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"},
            ],
            "assignment_context": {"language": "java"},
        }
        req = make_req(rubric, ai_process={"submitted": True, "total_json_files": 1, "valid_json_files": 1, "message_count": 5, "files": []})
        # R11: primary fails, no backup -> 1 source call, 0 ai_process calls
        token = main.SCORING_CONFIG.set(cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=make_http_response(401, {"error": "bad key"}))) as call1:
                res1 = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)
        self.assertEqual(1, call1.await_count)
        self.assertEqual(0, len([u for u in res1["call_usages"] if u["stage"] == "ai_process"]))

        # R12: primary fails, backup succeeds on source -> 0 ai_process calls on either primary or backup
        backup_ok = mock_source_ok([{"name": "核心功能", "score": 68, "max_score": 80, "comment": "backup"}], model="Qwen2.5-Coder-7B-Instruct")
        token2 = main.SCORING_CONFIG.set(cfg(local_url="http://backup.invalid/v1"))
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[make_http_response(401, {"error": "bad key"}), backup_ok])) as call2:
                res2 = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token2)
        self.assertEqual(2, call2.await_count)
        self.assertEqual(0, len([u for u in res2["call_usages"] if u["stage"] == "ai_process"]))
        self.assertEqual("local", res2["source_llm_result"]["model_source"])
        self.assertEqual(68.0, res2["auto_score"])
        self.assertIsNone(res2["total_score"])

        # Hard guard: direct process calls cannot use a historical rubric containing manual dimensions
        with self.assertRaises(main.ModelCallError) as ctx:
            await main.score_with_openai_compatible(
                req,
                base_url="https://primary.invalid/v1",
                api_key="sk-test",
                model="DeepSeek-R1",
                timeout=10,
                prompt_kind="ai_process",
            )
        self.assertEqual(main.ERROR_CONFIGURATION_ERROR, ctx.exception.error_code)

    async def test_r20_java_js_mixed_project_preserves_ast_and_scope_while_skipping_ai_process(self) -> None:
        rubric = {
            "dimensions": [
                {"name": "面向对象设计", "max_score": 80, "scoring_method": "ai_semantic", "criteria": "Java 类与接口"},
                {"name": "AI过程性应用", "max_score": 20, "scoring_method": "manual", "criteria": "AI 协作过程"},
            ],
            "assignment_context": {"language": "java", "title": "Java 作业"},
        }
        files = [
            {"path": "src/Main.java", "content": "public class Main { public static void main(String[] args) { System.out.println(1); } }\n"},
            {"path": "web/app.js", "content": "function helper() { const x = 1; return x; }\n"},
            {"path": "node_modules/pkg/index.js", "content": "export const lib = 1;\n"},
        ]
        req = make_req(rubric, file_tree=files)
        resp = mock_source_ok([{"name": "面向对象设计", "score": 74, "max_score": 80, "comment": "src/Main.java 第1行"}])
        token = main.SCORING_CONFIG.set(cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual("success", res["stage_statuses"]["ast_evidence"])
        self.assertEqual("success", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        scoring_files = [f["path"] for f in res["scoring_scope"]["files"] if f["role"] == "scoring"]
        self.assertEqual(["src/Main.java"], scoring_files)


if __name__ == "__main__":
    unittest.main()
