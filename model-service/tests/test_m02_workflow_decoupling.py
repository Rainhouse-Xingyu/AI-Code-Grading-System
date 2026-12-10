import json
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import main
from app.scoring_scope import ensure_scope


def make_response(status_code: int, body: dict, headers: dict | None = None) -> httpx.Response:
    req = httpx.Request("POST", "https://mock-llm.invalid/v1/chat/completions")
    return httpx.Response(status_code=status_code, json=body, headers=headers or {}, request=req)


def ok_source_response(model: str = "DeepSeek-R1", score: float = 75.0, tokens: int = 1200) -> httpx.Response:
    return make_response(200, {
        "model": model,
        "choices": [{
            "finish_reason": "stop",
            "message": {
                "content": json.dumps({
                    "total_score": score,
                    "dimension_scores": [{"name": "基础语法", "score": score, "max_score": 80, "comment": "src/Main.java 第1行正确"}],
                    "issues": [{"severity": "suggestion", "file": "src/Main.java", "line": 1, "description": "结构清晰"}],
                    "file_analysis": [{"file": "src/Main.java", "summary": "入口类", "risk": "无"}],
                    "report_markdown": f"源码评分 {score}/80",
                }, ensure_ascii=False)
            },
        }],
        "usage": {"prompt_tokens": int(tokens * 0.75), "completion_tokens": int(tokens * 0.25), "total_tokens": tokens},
    })


def ok_ai_process_response(model: str = "DeepSeek-R1", score: float = 16.0, tokens: int = 400) -> httpx.Response:
    return make_response(200, {
        "model": model,
        "choices": [{
            "finish_reason": "stop",
            "message": {
                "content": json.dumps({
                    "total_score": score,
                    "dimension_scores": [{"name": "AI过程性应用", "score": score, "max_score": 20, "comment": "有效使用 AI 调试"}],
                    "issues": [{"severity": "suggestion", "file": "ai_process", "line": 1, "description": "提问具体"}],
                    "file_analysis": [],
                    "report_markdown": f"AI过程性应用 {score}/20",
                }, ensure_ascii=False)
            },
        }],
        "usage": {"prompt_tokens": int(tokens * 0.75), "completion_tokens": int(tokens * 0.25), "total_tokens": tokens},
    })


def base_cfg(**overrides) -> dict:
    cfg = {
        "provider": "deepseek",
        "model": "DeepSeek-R1",
        "remote_enabled": True,
        "api_key": "sk-test-m02-key",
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
    cfg.update(overrides)
    return cfg


def build_request(*, valid_ai: bool = True, corrupted_ai: bool = False, submitted_ai: bool = True,
                  target_stages: list[str] | None = None, existing_stages: dict | None = None,
                  round_no: int = 1) -> main.ScoreRequest:
    rubric = {
        "dimensions": [
            {"dimension_id": "d_src", "name": "基础语法", "max_score": 80, "criteria": "Java 类与方法定义", "scoring_method": "ai_semantic"},
            {"dimension_id": "d_ai", "name": "AI过程性应用", "max_score": 20, "criteria": "合理使用 AI 工具", "scoring_method": "ai_semantic"},
        ],
        "assignment_context": {"language": "java", "title": "Java OOP"},
    }
    ai_process = {"submitted": False, "total_json_files": 0, "valid_json_files": 0, "message_count": 0, "files": []}
    if submitted_ai:
        if corrupted_ai:
            ai_process = {"submitted": True, "total_json_files": 1, "valid_json_files": 0, "message_count": 0, "files": [{"path": "chat.json", "error": "invalid json"}]}
        elif valid_ai:
            ai_process = {
                "submitted": True,
                "total_json_files": 1,
                "valid_json_files": 1,
                "message_count": 4,
                "files": [{"path": "chat.json", "messages": [{"role": "user", "content": "如何优化循环"}, {"role": "assistant", "content": "使用增强for"}]}],
            }
    code = ensure_scope({
        "declared_language": "java",
        "file_tree": [{"path": "src/Main.java", "content": "public class Main { public static void main(String[] args) { int x = 1; } }\n"}],
        "ai_process": ai_process,
    }, rubric)
    return main.ScoreRequest(
        task_id=901,
        submission_id=101,
        round_no=round_no,
        code_json=code,
        rubric_json=rubric,
        target_stages=target_stages,
        existing_stages=existing_stages,
    )


class M02WorkflowDecouplingTests(unittest.IsolatedAsyncioTestCase):
    async def test_r01_all_stages_succeed_with_exact_model_call_counts(self) -> None:
        # M02-R1 需求变更：AI过程性应用评分改由教师人工完成，模型只评分自动部分(80分)，AI过程自动阶段恒为 skipped（0次模型调用），最终总分待人工评分后生成。
        req = build_request()
        token = main.SCORING_CONFIG.set(base_cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[ok_source_response()])) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual(0, len([u for u in res["call_usages"] if u["stage"] == "ai_process"]))
        self.assertEqual("success", res["stage_statuses"]["ast_evidence"])
        self.assertEqual("success", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertEqual(75.0, res["auto_score"])
        self.assertEqual(80.0, res["auto_max_score"])
        self.assertEqual(20.0, res["manual_max_score"])
        self.assertIsNone(res["total_score"])
        self.assertEqual(1200, res["token_usage"])

    async def test_r02_source_failure_does_not_block_independent_ai_process(self) -> None:
        # M02-R1 需求变更：源码模型失败时保留 AST 证据与 AI 交互只读参考，且绝不调用 AI 过程评分模型（0次 AI 过程调用）。
        req = build_request()
        src_401 = make_response(401, {"error": {"message": "invalid api key"}})
        token = main.SCORING_CONFIG.set(base_cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[src_401])) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual(0, len([u for u in res["call_usages"] if u["stage"] == "ai_process"]))
        self.assertEqual("failed", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertIsNone(res["total_score"])
        self.assertEqual("valid", res["ai_process_result"]["interaction_reference"]["status"])
        self.assertEqual("AUTHENTICATION_ERROR", res["stages"]["source_llm"]["error_code"])

    async def test_r03_ai_process_failure_preserves_succeeded_source_llm_result(self) -> None:
        # M02-R1 需求变更：AI过程自动模型停用，即使交互记录异常也不会导致源码评分被丢弃或回退兜底，总分待人工补齐。
        req = build_request(corrupted_ai=True)
        token = main.SCORING_CONFIG.set(base_cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[ok_source_response(score=76.0)])) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual("success", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertEqual(76.0, res["source_llm_result"]["total_score"])
        self.assertNotEqual("fallback-local", res["model_name"])
        self.assertIsNone(res["total_score"])

    async def test_r04_corrupted_ai_json_preserves_source_and_never_reruns_source_or_backup(self) -> None:
        # M02-R1 需求变更：损坏 AI 交互 JSON 标记 interaction_reference.status="corrupted" 提示教师，不阻断源码评分且不触发源码/备用重试。
        req = build_request(corrupted_ai=True)
        token = main.SCORING_CONFIG.set(base_cfg(local_url="http://backup.invalid/v1"))
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=ok_source_response(score=74.0))) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        self.assertEqual("success", res["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertEqual(74.0, res["source_llm_result"]["total_score"])
        self.assertEqual("corrupted", res["ai_process_result"]["interaction_reference"]["status"])
        self.assertIsNone(res["total_score"])

    async def test_r05_ai_process_503_retries_only_ai_process_never_source(self) -> None:
        # M02-R1 需求变更：AI过程不再调用模型（0次调用）；验证源码阶段 503 仅对源码有限重试且不触发 AI 过程调用。
        req = build_request()
        src_503 = make_response(503, {"error": "temporary unavailable"})
        token = main.SCORING_CONFIG.set(base_cfg())
        try:
            with (
                patch.object(main, "http_post", new=AsyncMock(side_effect=[src_503, ok_source_response(score=72.0)])) as call,
                patch.object(main.asyncio, "sleep", new=AsyncMock()),
            ):
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(2, call.await_count)
        stages_called = [u["stage"] for u in res["call_usages"]]
        self.assertEqual(["source", "source"], stages_called)
        self.assertEqual(72.0, res["auto_score"])
        self.assertIsNone(res["total_score"])

    async def test_r06_ai_process_backup_fallback_never_reruns_source_model(self) -> None:
        # M02-R1 需求变更：主模型源码评分成功后，AI过程改由人工跳过，备用模型对源码和 AI 过程调用次数均为 0。
        req = build_request()
        token = main.SCORING_CONFIG.set(base_cfg(local_url="http://local-backup.invalid/v1"))
        try:
            with patch.object(
                main,
                "http_post",
                new=AsyncMock(side_effect=[ok_source_response(model="DeepSeek-R1", score=77.0)]),
            ) as call:
                res = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        source_calls = [u for u in res["call_usages"] if u["stage"] == "source"]
        local_source_calls = [u for u in source_calls if u["provider"] == "local"]
        ai_calls = [u for u in res["call_usages"] if u["stage"] == "ai_process"]
        self.assertEqual(1, len(source_calls))
        self.assertEqual(0, len(local_source_calls))
        self.assertEqual(0, len(ai_calls))
        self.assertEqual(1, call.await_count)
        self.assertEqual(77.0, res["auto_score"])
        self.assertIsNone(res["total_score"])
        self.assertEqual("DeepSeek-R1", res["source_llm_result"]["model_name"])

    async def test_r07_and_r08_stage_only_retry_and_source_backup_skip_already_succeeded_stage(self) -> None:
        # Scenario 1 (R08 + M02-R1 旧队列兼容): 即使旧任务 target_stages=['ai_process'] 且已有 source_llm，新版 worker 仍复用源码且 0 次模型调用！
        reused_source = {
            "model_name": "DeepSeek-R1",
            "model_source": "deepseek",
            "total_score": 78.0,
            "dimension_scores": [{"name": "基础语法", "score": 78.0, "max_score": 80, "comment": "ok"}],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "已缓存源码评分",
            "token_usage": 1200,
        }
        req_retry_ai = build_request(
            target_stages=["ai_process"],
            existing_stages={"source_llm": {"status": "success", "model_name": "DeepSeek-R1", "result": reused_source}},
        )
        token = main.SCORING_CONFIG.set(base_cfg())
        try:
            with patch.object(main, "http_post", new=AsyncMock()) as call:
                res = await main.score_configured(req_retry_ai)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(0, call.await_count)
        self.assertEqual("skipped", res["stage_statuses"]["ai_process"])
        self.assertTrue(res["stages"]["source_llm"]["reused"])
        self.assertEqual(78.0, res["auto_score"])
        self.assertIsNone(res["total_score"])

        # Scenario 2 (R07): 仅重试 source_llm（切换备用模型）时，AI过程恒跳过且 0 次 AI 过程模型调用。
        req_retry_src = build_request(target_stages=["source_llm"])
        src_401 = make_response(401, {"error": "primary expired"})
        token = main.SCORING_CONFIG.set(base_cfg(local_url="http://local-backup.invalid/v1"))
        try:
            with patch.object(
                main,
                "http_post",
                new=AsyncMock(side_effect=[src_401, ok_source_response(model="Qwen2.5-Coder-7B-Instruct", score=70.0)]),
            ) as call2:
                res2 = await main.score_configured(req_retry_src)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(2, call2.await_count)
        self.assertEqual(0, len([u for u in res2["call_usages"] if u["stage"] == "ai_process"]))
        self.assertEqual("skipped", res2["stage_statuses"]["ai_process"])
        self.assertEqual(70.0, res2["auto_score"])
        self.assertIsNone(res2["total_score"])


if __name__ == "__main__":
    unittest.main()
