import json
from pathlib import Path
import sys
import unittest
from unittest.mock import AsyncMock, patch
import xml.etree.ElementTree as ET
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app import main
from app.code_evidence import analyze_code, compact_evidence_for_prompt
from app.scoring_scope import ensure_scope, for_dimensions

REPO_ROOT = Path(__file__).resolve().parents[2]


def load_excel_30_rubric() -> dict:
    xlsx = REPO_ROOT / "frontend/public/rubric-templates/评分模板.xlsx"
    with zipfile.ZipFile(xlsx) as z:
        ns = {"a": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
        ss = [
            "".join(t.text or "" for t in si.findall(".//a:t", ns))
            for si in ET.fromstring(z.read("xl/sharedStrings.xml")).findall("a:si", ns)
        ]
        root = ET.fromstring(z.read("xl/worksheets/sheet1.xml"))
        rows = root.findall(".//a:sheetData/a:row", ns)
    items = []
    for idx, r in enumerate(rows[1:], start=1):
        vals = [
            ss[int(c.find("a:v", ns).text)]
            if c.attrib.get("t") == "s"
            else (c.find("a:v", ns).text if c.find("a:v", ns) is not None else "")
            for c in r.findall("a:c", ns)
        ]
        dim_name, _weight, point_name, point_score, criteria = vals
        scoring_method = "manual" if "系统交互" in point_name else ("ai_only" if "新技术" in point_name else "ai_semantic")
        items.append({
            "dimension_id": f"dim-{idx}",
            "name": f"{dim_name} - {point_name}",
            "original_score": float(point_score),
            "weight": float(point_score),
            "max_score": float(point_score),
            "criteria": criteria,
            "scoring_method": scoring_method,
            "items": [{
                "name": point_name,
                "original_score": float(point_score),
                "max_score": float(point_score),
                "criteria": criteria,
            }],
        })
    return {"rubric_name": "归一化评分标准", "total_score": 100, "dimensions": items}


def make_http_response(status: int, payload: dict | str, headers: dict | None = None) -> main.httpx.Response:
    req = main.httpx.Request("POST", "https://mock-gateway.invalid/v1/chat/completions")
    if isinstance(payload, str):
        return main.httpx.Response(status, request=req, text=payload, headers=headers or {})
    return main.httpx.Response(status, request=req, json=payload, headers=headers or {})


def base_config(**overrides) -> dict:
    cfg = {
        "provider": "deepseek",
        "model": "DeepSeek/DeepSeek-R1",
        "remote_enabled": True,
        "api_key": "sk-test-secret-key-99999999",
        "base_url": "https://mock-gateway.invalid/v1/models",
        "local_url": "",
        "local_key": "",
        "local_model": "Qwen2.5-Coder-7B-Instruct",
        "remote_timeout": 30,
        "local_timeout": 30,
        "output_token_param": "max_completion_tokens",
        "max_tokens": 8192,
        "max_tokens_limit": 16384,
        "local_output_token_param": "max_tokens",
        "local_max_tokens": 4096,
        "local_max_tokens_limit": 8192,
        "max_task_requests": 6,
        "max_task_duration_seconds": 300,
    }
    cfg.update(overrides)
    return cfg


class M01StrictDimensionValidationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.rubric_3 = {
            "dimensions": [
                {"dimension_id": "d1", "name": "变量与数据类型", "max_score": 30},
                {"dimension_id": "d2", "name": "流程控制", "max_score": 40},
                {"dimension_id": "d3", "name": "面向对象设计", "max_score": 30},
            ]
        }

    def test_full_29_source_dimensions_pass_and_manual_excluded(self) -> None:
        full_rubric = load_excel_30_rubric()
        source_dims = [d for d in full_rubric["dimensions"] if d["scoring_method"] != "manual"]
        self.assertEqual(29, len(source_dims))
        raw = {
            "total_score": 0,  # deliberately wrong; server must recalculate
            "dimension_scores": [
                {"dimension_id": d["dimension_id"], "name": d["name"], "score": d["max_score"], "max_score": d["max_score"], "comment": "src/Main.java 第1行满足要求"}
                for d in reversed(source_dims)  # reversed order must NOT misalign
            ],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "完整评分报告",
        }
        normalized = main.normalize_result(raw, full_rubric, exclude_manual=True)
        main.validate_result(normalized, full_rubric, exclude_manual=True)
        self.assertEqual(29, len(normalized["dimension_scores"]))
        self.assertEqual(source_dims[0]["name"], normalized["dimension_scores"][0]["name"])
        # 29 source dimensions in built-in 评分模板.xlsx sum to 85.0 (manual 系统交互性 = 15.0)
        self.assertEqual(85.0, normalized["total_score"])

    def test_partial_2_of_29_dimensions_rejected_never_zero_padded(self) -> None:
        full_rubric = load_excel_30_rubric()
        source_dims = [d for d in full_rubric["dimensions"] if d["scoring_method"] != "manual"]
        raw = {
            "total_score": 5,
            "dimension_scores": [
                {"name": source_dims[0]["name"], "score": 1, "comment": "ok"},
                {"name": source_dims[1]["name"], "score": 1, "comment": "ok"},
            ],
            "issues": [],
            "report_markdown": "incomplete",
        }
        with self.assertRaises(main.ModelCallError) as ctx:
            main.normalize_result(raw, full_rubric, exclude_manual=True)
        self.assertEqual(main.ERROR_INCOMPLETE_DIMENSIONS, ctx.exception.error_code)
        self.assertEqual(27, len(ctx.exception.details["missing_dimensions"]))

    def test_empty_json_and_empty_array_rejected(self) -> None:
        for raw in [{}, {"dimension_scores": []}, {"dimension_scores": None}]:
            with self.subTest(raw=raw):
                with self.assertRaises(main.ModelCallError) as ctx:
                    main.normalize_result(raw, self.rubric_3)
                self.assertEqual(main.ERROR_INCOMPLETE_DIMENSIONS, ctx.exception.error_code)

    def test_duplicate_unknown_and_ambiguous_dimensions_rejected(self) -> None:
        # Duplicate
        dup_raw = {
            "dimension_scores": [
                {"name": "变量与数据类型", "score": 20},
                {"name": "变量与数据类型", "score": 25},
                {"name": "流程控制", "score": 30},
            ]
        }
        with self.assertRaises(main.ModelCallError) as ctx:
            main.normalize_result(dup_raw, self.rubric_3)
        self.assertEqual(main.ERROR_INCOMPLETE_DIMENSIONS, ctx.exception.error_code)
        self.assertIn("变量与数据类型", ctx.exception.details["duplicate_dimensions"])

        # Unknown
        unk_raw = {
            "dimension_scores": [
                {"name": "变量与数据类型", "score": 20},
                {"name": "流程控制", "score": 30},
                {"name": "不存在的维度", "score": 10},
            ]
        }
        with self.assertRaises(main.ModelCallError) as ctx:
            main.normalize_result(unk_raw, self.rubric_3)
        self.assertEqual(main.ERROR_INCOMPLETE_DIMENSIONS, ctx.exception.error_code)
        self.assertIn("不存在的维度", ctx.exception.details["unknown_dimensions"])

        # Ambiguous near-name
        ambig_rubric = {"dimensions": [{"name": "循环结构-for", "max_score": 50}, {"name": "循环结构-while", "max_score": 50}]}
        ambig_raw = {"dimension_scores": [{"name": "循环结构", "score": 40}, {"name": "循环结构-while", "score": 40}]}
        with self.assertRaises(main.ModelCallError) as ctx:
            main.normalize_result(ambig_raw, ambig_rubric)
        self.assertEqual(main.ERROR_INCOMPLETE_DIMENSIONS, ctx.exception.error_code)
        self.assertTrue(ctx.exception.details["ambiguous_dimensions"])

    def test_out_of_order_and_legitimate_zero_score_accepted(self) -> None:
        raw = {
            "dimension_scores": [
                {"name": "面向对象设计", "score": 0, "comment": "未编写类与对象，合法 0 分"},
                {"name": "变量与数据类型", "score": 25, "comment": "良好"},
                {"name": "流程控制", "score": 35, "comment": "完整"},
            ],
            "issues": [],
            "report_markdown": "",
        }
        normalized = main.normalize_result(raw, self.rubric_3)
        main.validate_result(normalized, self.rubric_3)
        self.assertEqual(60.0, normalized["total_score"])
        self.assertEqual("变量与数据类型", normalized["dimension_scores"][0]["name"])
        self.assertEqual(0.0, normalized["dimension_scores"][2]["score"])
        # Empty report_markdown is losslessly synthesized by server
        self.assertIn("面向对象设计", normalized["report_markdown"])

    def test_invalid_scores_rejected(self) -> None:
        bad_scores = [None, True, False, "abc", "", float("nan"), float("inf"), -1, 30.01, 999]
        for bad in bad_scores:
            with self.subTest(bad=bad):
                raw = {
                    "dimension_scores": [
                        {"name": "变量与数据类型", "score": bad},
                        {"name": "流程控制", "score": 20},
                        {"name": "面向对象设计", "score": 20},
                    ]
                }
                with self.assertRaises(main.ModelCallError) as ctx:
                    main.normalize_result(raw, self.rubric_3)
                self.assertEqual(main.ERROR_INVALID_SCORE, ctx.exception.error_code)


class M01PromptDedupAndDependencyGraphTests(unittest.TestCase):
    def test_dependency_graph_preserves_valid_edges_and_separates_auxiliary_without_leaking_vendor(self) -> None:
        code = {
            "declared_language": "java",
            "file_tree": [
                {"path": "src/Main.java", "language": "java", "content": "class Main { Service s = new Service(); }"},
                {"path": "src/Service.java", "language": "java", "content": "class Service { int run() { return 1; } }"},
                {"path": "web/app.js", "language": "javascript", "content": "const x = 1;"},
                {"path": "vendor/ThirdParty.java", "language": "java", "content": "class ThirdParty {}"},
            ],
            "dependency_graph": {
                "nodes": [
                    {"id": "src/Main.java", "language": "java"},
                    {"id": "src/Service.java", "language": "java"},
                    {"id": "web/app.js", "language": "javascript", "methods": ["JS_SECRET"]},
                    {"id": "vendor/ThirdParty.java", "language": "java", "methods": ["VENDOR_SECRET"]},
                ],
                "edges": [
                    {"from": "src/Main.java", "to": "src/Service.java", "type": "object_creation"},
                    {"from": "src/Main.java", "to": "web/app.js", "type": "reference"},
                    {"from": "src/Main.java", "to": "vendor/ThirdParty.java", "type": "import"},
                    {"from": "web/app.js", "to": "src/Service.java", "type": "call"},
                ],
                "dependencies": [
                    {"from_file": "src/Main.java", "from_class": "Main", "to_file": "src/Service.java", "to_class": "Service", "type": "object_creation", "detail": "new Service"},
                    {"from_file": "src/Main.java", "from_class": "Main", "to_file": "vendor/ThirdParty.java", "to_class": "ThirdParty", "type": "import", "detail": "import ThirdParty"},
                ],
            },
        }
        rubric = {"dimensions": [{"name": "Java设计", "max_score": 100}]}
        scoped = ensure_scope(code, rubric)
        narrowed = for_dimensions(scoped, rubric["dimensions"])
        graph = narrowed["dependency_graph"]
        self.assertEqual(["src/Main.java", "src/Service.java"], [n["id"] for n in graph["nodes"]])
        self.assertEqual(1, len(graph["edges"]))
        self.assertEqual("src/Main.java", graph["edges"][0]["from"])
        self.assertEqual("src/Service.java", graph["edges"][0]["to"])
        self.assertEqual("scoring", graph["edges"][0]["target_role"])
        self.assertEqual(1, len(graph["dependencies"]))
        self.assertEqual(1, len(graph["auxiliary_references"]))
        self.assertEqual("web/app.js", graph["auxiliary_references"][0]["to"])
        self.assertEqual("context", graph["auxiliary_references"][0]["target_role"])
        serialized = json.dumps(graph, ensure_ascii=False)
        self.assertNotIn("VENDOR_SECRET", serialized)
        self.assertNotIn("vendor/ThirdParty.java", serialized)
        self.assertNotIn("JS_SECRET", serialized)

    def test_prompt_deduplication_reduces_request_size_over_50_percent_and_preserves_ast_and_rubric(self) -> None:
        sample_java = "\n".join(
            [f"public class Service{i} {{ int v{i} = {i}; public int f{i}(int x) {{ return x + v{i}; }} }}" for i in range(1, 21)]
        )
        base_code = {
            "declared_language": "java",
            "language": "java",
            "file_tree": [{"path": f"src/Service{i}.java", "language": "java", "content": sample_java} for i in range(1, 6)],
            "dependency_graph": {
                "nodes": [{"id": f"src/Service{i}.java", "language": "java"} for i in range(1, 6)],
                "edges": [{"from": "src/Service1.java", "to": "src/Service2.java", "type": "method_call"}],
            },
        }
        full_rubric = load_excel_30_rubric()
        source_dims = [d for d in full_rubric["dimensions"] if d["scoring_method"] != "manual"]
        source_rubric = {**full_rubric, "dimensions": source_dims}
        scoped = ensure_scope(base_code, source_rubric)
        group_code = for_dimensions(scoped, source_dims)
        evidence = analyze_code(group_code, source_rubric)
        req = main.ScoreRequest(task_id=101, submission_id=201, code_json=group_code, rubric_json=source_rubric)

        compact_rubric = main.compact_rubric_for_prompt(source_rubric)
        system_msg = main.build_system_prompt(compact_rubric, "source")
        user_msg = main.build_prompt(req, source_rubric, "source", include_rubric=False, precomputed_evidence=evidence)
        full_payload = system_msg + "\n" + user_msg

        # Every single source dimension name and criteria is still present, exactly ONCE!
        for dim in source_dims:
            self.assertIn(dim["name"], system_msg)
            encoded_criteria = json.dumps(dim["criteria"].strip(), ensure_ascii=False)
            self.assertEqual(1, full_payload.count(encoded_criteria), f"criteria count mismatch for {dim['name']}")

        # No UI report_markdown or nested scoring_scope inside rule_evidence
        self.assertNotIn("## 评分范围", full_payload)
        self.assertNotIn("## 语言与 AST 规则证据", full_payload)
        self.assertEqual(1, full_payload.count("评分范围 (scoring_scope):"))
        self.assertEqual(1, full_payload.count("跨文件依赖关系 (dependency_graph):"))
        self.assertEqual(1, full_payload.count("安全扫描结果 (security_scan):"))
        # AST facts & node_types preserved
        self.assertIn('"node_type": "method_declaration"', user_msg)
        # Baseline M00 was 83,244 chars; target is >= 50% reduction (< 41,622 chars)
        self.assertLess(len(full_payload), 41622)


class M01HttpRetryBudgetAndUsageTests(unittest.IsolatedAsyncioTestCase):
    def sample_request(self, *, ai_process: dict | None = None) -> main.ScoreRequest:
        code = {
            "declared_language": "java",
            "file_tree": [{"path": "src/Main.java", "language": "java", "content": "class Main { int x = 1; }"}],
        }
        dims = [{"dimension_id": "d1", "name": "基础语法", "max_score": 80}]
        if ai_process is not None:
            code["ai_process"] = ai_process
            dims.append({"dimension_id": "d2", "name": "AI过程性应用", "max_score": 20, "scoring_method": "manual"})
        return main.ScoreRequest(task_id=501, submission_id=601, code_json=code, rubric_json={"dimensions": dims})

    async def test_output_param_modes_and_length_budget_step_up_once(self) -> None:
        req = self.sample_request()
        good_content = json.dumps({
            "total_score": 72,
            "dimension_scores": [{"name": "基础语法", "score": 72, "max_score": 80, "comment": "src/Main.java 第1行"}],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "总体良好",
        })
        # 1) First call hits finish_reason=length with content=None (reasoning exhausted 8192);
        #    second call steps up to 16384 and succeeds; BOTH calls' usage are accumulated!
        resp_trunc = make_http_response(200, {
            "model": "Pro/deepseek-ai/DeepSeek-R1",
            "choices": [{"finish_reason": "length", "message": {"role": "assistant", "content": None, "reasoning_content": "secret thinking"}}],
            "usage": {"prompt_tokens": 5000, "completion_tokens": 8192, "total_tokens": 13192, "completion_tokens_details": {"reasoning_tokens": 8192}},
        })
        resp_ok = make_http_response(200, {
            "model": "Pro/deepseek-ai/DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"role": "assistant", "content": good_content}}],
            "usage": {"prompt_tokens": 5000, "completion_tokens": 3000, "total_tokens": 8000, "completion_tokens_details": {"reasoning_tokens": 2200}},
        })
        cfg = base_config(output_token_param="max_tokens", max_tokens=8192, max_tokens_limit=16384)
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[resp_trunc, resp_ok])) as call:
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(2, call.await_count)
        body1 = call.await_args_list[0].kwargs["json"]
        body2 = call.await_args_list[1].kwargs["json"]
        self.assertEqual(8192, body1["max_tokens"])
        self.assertNotIn("max_completion_tokens", body1)
        self.assertEqual(16384, body2["max_tokens"])
        self.assertEqual("Pro/deepseek-ai/DeepSeek-R1", result["model_name"])
        self.assertEqual(21192, result["token_usage"])
        self.assertEqual(10000, result["prompt_tokens"])
        self.assertEqual(11192, result["completion_tokens"])
        self.assertEqual(10392, result["reasoning_tokens"])  # subset, NOT double-counted in total_tokens
        self.assertEqual("actual", result["usage_source"])
        self.assertEqual(2, len(result["call_usages"]))
        self.assertEqual(main.ERROR_OUTPUT_LIMIT_EXCEEDED, result["call_usages"][0]["error_code"])

    async def test_omit_mode_sends_neither_token_limit_and_does_not_retry_at_max(self) -> None:
        req = self.sample_request()
        resp_trunc = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "length", "message": {"role": "assistant", "content": '{"total_score": 80'}}],
            "usage": {"prompt_tokens": 1000, "completion_tokens": 16384, "total_tokens": 17384},
        })
        cfg = base_config(output_token_param="omit", max_tokens=16384, max_tokens_limit=16384)
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=resp_trunc)) as call:
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(1, call.await_count)
        body = call.await_args_list[0].kwargs["json"]
        self.assertNotIn("max_tokens", body)
        self.assertNotIn("max_completion_tokens", body)
        self.assertEqual("fallback-local", result["model_name"])
        self.assertEqual(main.ERROR_OUTPUT_LIMIT_EXCEEDED, result["error_code"])
        # Even though scoring failed & fell back, consumed tokens are preserved!
        self.assertEqual(17384, result["token_usage"])
        self.assertEqual(1000, result["prompt_tokens"])
        self.assertEqual(16384, result["completion_tokens"])

    async def test_non_retryable_http_errors_do_not_retry_and_429_503_retry_bounded(self) -> None:
        req = self.sample_request()
        for status, expected_code in [
            (401, main.ERROR_AUTHENTICATION_ERROR),
            (403, main.ERROR_AUTHENTICATION_ERROR),
            (404, main.ERROR_MODEL_NOT_FOUND),
            (413, main.ERROR_REQUEST_TOO_LARGE),
            (400, main.ERROR_CONFIGURATION_ERROR),
        ]:
            with self.subTest(status=status):
                resp = make_http_response(status, {"error": {"message": f"err {status}"}})
                cfg = base_config()
                token = main.SCORING_CONFIG.set(cfg)
                try:
                    with patch.object(main, "http_post", new=AsyncMock(return_value=resp)) as call:
                        result = await main.score_configured(req)
                finally:
                    main.SCORING_CONFIG.reset(token)
                self.assertEqual(1, call.await_count, f"HTTP {status} must NOT retry")
                self.assertEqual(expected_code, result["error_code"])
                self.assertIn(expected_code, result["fallback_reason"])

        # HTTP 429 honors Retry-After and succeeds on retry
        good_content = json.dumps({
            "total_score": 70,
            "dimension_scores": [{"name": "基础语法", "score": 70, "max_score": 80, "comment": "ok"}],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "ok",
        })
        resp_429 = make_http_response(429, {"error": "rate limit"}, headers={"Retry-After": "2"})
        resp_503 = make_http_response(503, {"error": "unavailable"})
        resp_ok = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"content": good_content}}],
            "usage": {"prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 150},
        })
        cfg = base_config()
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with (
                patch.object(main, "http_post", new=AsyncMock(side_effect=[resp_429, resp_503, resp_ok])) as call,
                patch.object(main.asyncio, "sleep", new=AsyncMock()) as sleep_mock,
            ):
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)
        self.assertEqual(3, call.await_count)
        self.assertEqual(2.0, sleep_mock.await_args_list[0].args[0])  # Retry-After honored
        self.assertEqual(70.0, result["total_score"])

    async def test_timeouts_classified_and_independent_backup_model_config_used(self) -> None:
        req = self.sample_request()
        good_content = json.dumps({
            "total_score": 68,
            "dimension_scores": [{"name": "基础语法", "score": 68, "max_score": 80, "comment": "backup ok"}],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "backup ok",
        })
        backup_ok = make_http_response(200, {
            "model": "Qwen2.5-Coder-7B-Instruct",
            "choices": [{"finish_reason": "stop", "message": {"content": good_content}}],
            "usage": {"prompt_tokens": 200, "completion_tokens": 100, "total_tokens": 300},
        })
        cfg = base_config(
            output_token_param="max_completion_tokens",
            max_tokens=12000,
            local_url="http://local-backup.invalid/v1",
            local_output_token_param="max_tokens",
            local_max_tokens=4096,
            local_max_tokens_limit=6144,
        )
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with (
                patch.object(
                    main,
                    "http_post",
                    new=AsyncMock(side_effect=[
                        main.httpx.ConnectTimeout("connect timeout"),
                        main.httpx.ReadTimeout("read timeout"),
                        main.httpx.ReadTimeout("read timeout 2"),
                        backup_ok,
                    ]),
                ) as call,
                patch.object(main.asyncio, "sleep", new=AsyncMock()),
            ):
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(4, call.await_count)
        # Primary sent max_completion_tokens=12000; backup independently sent max_tokens=4096
        self.assertEqual(12000, call.await_args_list[0].kwargs["json"]["max_completion_tokens"])
        self.assertEqual(4096, call.await_args_list[3].kwargs["json"]["max_tokens"])
        self.assertNotIn("max_completion_tokens", call.await_args_list[3].kwargs["json"])
        self.assertEqual("local", result["model_source"])
        self.assertEqual(main.ERROR_READ_TIMEOUT, result["primary_error_code"])
        self.assertEqual(300, result["token_usage"])
        self.assertEqual(4, len(result["call_usages"]))

    async def test_corrupted_ai_process_json_does_not_rerun_source_llm_or_backup(self) -> None:
        req = self.sample_request(ai_process={"submitted": True, "total_json_files": 1, "valid_json_files": 0, "files": []})
        src_ok = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({
                "total_score": 75,
                "dimension_scores": [{"name": "基础语法", "score": 75, "max_score": 80, "comment": "ok"}],
                "issues": [],
                "file_analysis": [],
                "report_markdown": "ok",
            })}}],
            "usage": {"prompt_tokens": 1200, "completion_tokens": 400, "total_tokens": 1600},
        })
        cfg = base_config(local_url="http://local-backup.invalid/v1")
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=src_ok)) as call:
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        # M02-R1 需求变更：AI过程性应用评分改由教师人工完成，损坏的 AI 交互 JSON 仅作提示，不阻断源码评分且不触发源码重跑/备用模型回退，AI 过程模型调用次数恒为 0。
        self.assertEqual(1, call.await_count)
        self.assertEqual("success", result["stage_statuses"]["source_llm"])
        self.assertEqual("skipped", result["stage_statuses"]["ai_process"])
        self.assertEqual("corrupted", result["ai_process_result"]["interaction_reference"]["status"])
        self.assertEqual(75.0, result["auto_score"])
        self.assertIsNone(result["total_score"])
        self.assertEqual(1600, result["token_usage"])

    async def test_single_language_task_calls_analyze_code_only_once_and_sanitizes_secrets(self) -> None:
        req = self.sample_request()
        src_ok = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({
                "total_score": 78,
                "dimension_scores": [{"name": "基础语法", "score": 78, "max_score": 80, "comment": "src/Main.java 第1行"}],
                "issues": [],
                "file_analysis": [],
                "report_markdown": "ok",
            })}}],
            "usage": {"prompt_tokens": 500, "completion_tokens": 200, "total_tokens": 700},
        })
        cfg = base_config()
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with (
                patch.object(main, "analyze_code", wraps=analyze_code) as analyze_spy,
                patch.object(main, "http_post", new=AsyncMock(return_value=src_ok)),
            ):
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)
        self.assertEqual(1, analyze_spy.call_count)
        self.assertEqual(78.0, result["total_score"])

        sanitized = main.sanitize_log_text("Authorization: Bearer sk-1234567890abcdef api_key=mysecret")
        self.assertNotIn("sk-1234567890abcdef", sanitized)
        self.assertNotIn("mysecret", sanitized)

    async def test_finish_reason_length_with_parseable_json_still_rejected_as_output_limit(self) -> None:
        req = self.sample_request()
        # Even though the JSON text parses syntactically, finish_reason=length MUST NOT be accepted as success!
        valid_looking_json = json.dumps({
            "total_score": 80,
            "dimension_scores": [{"name": "基础语法", "score": 80, "max_score": 80, "comment": "truncated"}],
            "issues": [],
            "file_analysis": [],
            "report_markdown": "ok",
        })
        resp_len = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "length", "message": {"role": "assistant", "content": valid_looking_json}}],
            "usage": {"prompt_tokens": 1000, "completion_tokens": 8192, "total_tokens": 9192},
        })
        resp_ok = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"role": "assistant", "content": valid_looking_json}}],
            "usage": {"prompt_tokens": 1000, "completion_tokens": 4000, "total_tokens": 5000},
        })
        cfg = base_config(output_token_param="max_tokens", max_tokens=8192, max_tokens_limit=16384)
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(side_effect=[resp_len, resp_ok])) as call:
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        self.assertEqual(2, call.await_count)
        self.assertEqual(16384, call.await_args_list[1].kwargs["json"]["max_tokens"])
        self.assertEqual(main.ERROR_OUTPUT_LIMIT_EXCEEDED, result["call_usages"][0]["error_code"])
        self.assertEqual(14192, result["token_usage"])

    async def test_task_duration_guardrail_clamps_timeout_and_aborts_excessive_retry_after(self) -> None:
        req = self.sample_request()
        resp_429 = make_http_response(429, {"error": "rate limited"}, headers={"Retry-After": "45"})
        cfg = base_config(remote_timeout=600, max_task_duration_seconds=30)
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with (
                patch.object(main, "http_post", new=AsyncMock(return_value=resp_429)) as call,
                patch.object(main.asyncio, "sleep", new=AsyncMock()) as sleep_mock,
            ):
                result = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)

        # Effective HTTP timeout was clamped to <= 30s (NOT 600s), and 45s Retry-After exceeded remaining 30s so no sleep/retry!
        self.assertEqual(1, call.await_count)
        self.assertLessEqual(call.await_args_list[0].kwargs["timeout"], 30)
        sleep_mock.assert_not_awaited()
        self.assertEqual(main.ERROR_RATE_LIMITED, result["error_code"])

    async def test_distinct_execution_ids_for_duplicate_redis_deliveries_and_rubric_bands_preserved(self) -> None:
        # 1) Rubric scoring_bands & AST multi-line spans preserved losslessly
        rich_rubric = {
            "dimensions": [{
                "dimension_id": "d1",
                "name": "流程控制 - 循环结构",
                "max_score": 20,
                "criteria": "正确使用循环",
                "scoring_bands": [{"score_min": 0, "score_max": 10, "criteria": "基础"}, {"score_min": 11, "score_max": 20, "criteria": "完整"}],
                "syntax_requirements": [{"language": "java", "any_of": ["for", "while"]}],
                "items": [{"name": "循环结构", "max_score": 20, "criteria": "正确使用循环"}],
            }]
        }
        compact_r = main.compact_rubric_for_prompt(rich_rubric)
        self.assertEqual(2, len(compact_r["dimensions"][0]["scoring_bands"]))
        self.assertEqual(1, len(compact_r["dimensions"][0]["syntax_requirements"]))

        multiline_java = "public class A {\n  public int f() {\n    for (int i = 0; i < 3; i++) {\n      int x = i;\n    }\n    return 1;\n  }\n}\n"
        ev = analyze_code({"declared_language": "java", "file_tree": [{"path": "A.java", "content": multiline_java}]}, rich_rubric)
        compact_ev = compact_evidence_for_prompt(ev)
        # Every (concept, node_type, line) fact from raw AST is preserved in compact_ev
        raw_triples = {(f["concept"], f["node_type"], f["line"]) for f in ev["files"][0]["facts"]}
        compact_triples = {(f["concept"], f["node_type"], line) for f in compact_ev["files"][0]["facts"] for line in f["lines"]}
        self.assertEqual(raw_triples, compact_triples)
        # Multi-line spans (e.g. class_declaration 1-8, method_declaration 2-7) are also preserved
        all_spans = {sp for f in compact_ev["files"][0]["facts"] for sp in f.get("spans", [])}
        self.assertIn("1-8", all_spans)

        # 2) Two separate executions of the same task_id get distinct execution_ids
        req = self.sample_request()
        src_ok = make_http_response(200, {
            "model": "DeepSeek-R1",
            "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({
                "total_score": 70,
                "dimension_scores": [{"name": "基础语法", "score": 70, "max_score": 80, "comment": "ok"}],
                "issues": [],
                "file_analysis": [],
                "report_markdown": "ok",
            })}}],
            "usage": {"prompt_tokens": 500, "completion_tokens": 100, "total_tokens": 600},
        })
        cfg = base_config()
        token = main.SCORING_CONFIG.set(cfg)
        try:
            with patch.object(main, "http_post", new=AsyncMock(return_value=src_ok)):
                res1 = await main.score_configured(req)
                res2 = await main.score_configured(req)
        finally:
            main.SCORING_CONFIG.reset(token)
        self.assertNotEqual(res1["execution_id"], res2["execution_id"])
        self.assertEqual(res1["execution_id"], res1["call_usages"][0]["execution_id"])
        self.assertEqual(res2["execution_id"], res2["call_usages"][0]["execution_id"])


if __name__ == "__main__":
    unittest.main()
