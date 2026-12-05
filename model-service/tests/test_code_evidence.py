import json
import sys
from pathlib import Path
import unittest
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app.code_evidence import analyze_code, check_citations
from app import main


def evidence(path, content, dimensions=None, declared="auto", **extra):
    return analyze_code({"declared_language": declared, "file_tree": [{"path": path, "content": content, **extra}]}, {"dimensions": dimensions or []})


class CodeEvidenceTests(unittest.TestCase):
    def test_each_language_has_real_structural_facts_without_a_rule_grade(self):
        cases = {
            "Main.java": "class Main { int value = 1; int run() { return value; } }",
            "main.js": "const run = (x) => x + 1; let result = run(1);",
            "main.py": "value = 1\ndef run(x):\n    return x + 1\n",
            "main.c": "int run(void) { int value = 1; return value; }",
            "main.cpp": "int run() { auto value = 1; return value; }",
        }
        for path, code in cases.items():
            with self.subTest(path=path):
                result = evidence(path, code)
                file = result["files"][0]
                self.assertEqual("verified", file["status"])
                self.assertGreater(file["concept_counts"]["variable"], 0)
                self.assertGreater(file["concept_counts"]["function"], 0)
                self.assertTrue(all(fact["line"] > 0 and fact["file"] == path for fact in file["facts"]))
                self.assertNotIn("total_score", result)
                self.assertEqual([], result["dimension_scores"])

    def test_javascript_alternatives_satisfy_one_requirement_not_three(self):
        dimension = {"name": "变量声明", "syntax_requirements": [{"language": "javascript", "any_of": ["let", "const", "var"]}]}
        for declaration in ["let", "const", "var"]:
            with self.subTest(declaration=declaration):
                result = evidence("main.js", f"{declaration} value = 1;", [dimension])
                self.assertEqual("satisfied", result["checks"][0]["status"])
                self.assertNotIn("关键字命中", result["report_markdown"])

    def test_arrow_function_is_a_function_without_function_keyword(self):
        result = evidence("main.js", "const increment = (value) => value + 1;")
        self.assertEqual(1, result["files"][0]["concept_counts"]["function"])
        self.assertNotIn("function", result["files"][0]["syntax"])

    def test_explicit_const_requirement_is_not_satisfied_by_let(self):
        dimension = {"name": "常量", "syntax_requirements": [{"all_of": ["const"], "none_of": ["var"]}]}
        self.assertEqual("violated", evidence("main.js", "let x = 1;", [dimension])["checks"][0]["status"])
        self.assertEqual("satisfied", evidence("main.js", "const x = 1;", [dimension])["checks"][0]["status"])

    def test_comments_strings_and_file_names_cannot_satisfy_syntax(self):
        dimension = {"name": "循环", "syntax_requirements": [{"any_of": ["for", "while"]}]}
        result = evidence("for-while.js", '// for (;;) {}\nconst text = "while function var";', [dimension])
        self.assertEqual("violated", result["checks"][0]["status"])
        self.assertNotIn("loop", result["files"][0]["concept_counts"])
        self.assertEqual(["const"], result["files"][0]["syntax"])

    def test_invalid_empty_or_truncated_source_is_unverified_not_missing(self):
        dimension = {"name": "循环", "syntax_requirements": [{"all_of": ["for"]}]}
        for content, extra in [("class Main {", {}), ("", {}), ("class Main {}", {"content_truncated": True})]:
            with self.subTest(content=content, extra=extra):
                result = evidence("Main.java", content, [dimension], **extra)
                self.assertEqual("unverified", result["files"][0]["status"])
                self.assertEqual("unverified", result["checks"][0]["status"])
                self.assertTrue(result["review_required"])

    def test_language_mismatch_is_reported_without_adding_a_penalty(self):
        result = evidence("main.py", "def run():\n    return 1\n", declared="java")
        self.assertEqual([], result["files"])
        self.assertTrue(result["review_required"])
        self.assertEqual(["java"], result["scoring_scope"]["target_languages"])
        self.assertNotIn("score", result)
        self.assertIn("非目标语言", result["report_markdown"])

    def test_failed_parse_does_not_change_the_selected_language(self):
        result = evidence("wrong.java", "def run():\n    return 1\n")
        self.assertEqual("java", result["files"][0]["language"])
        self.assertEqual("unverified", result["files"][0]["status"])

    def test_mixed_languages_keep_independent_facts(self):
        result = analyze_code({"declared_language": "mixed", "file_tree": [
            {"path": "main.js", "content": "const a = 1;"},
            {"path": "main.py", "content": "a = 1\n"},
        ]}, {"scoring_scope": {"target_languages": ["javascript", "python"]}})
        self.assertEqual(["javascript", "python"], result["detected_languages"])
        self.assertFalse(result["review_required"])

    def test_missing_parser_is_visible_and_not_a_zero_grade(self):
        with patch("app.code_evidence._parse", side_effect=ImportError):
            result = evidence("Main.java", "class Main {}")
        self.assertEqual("unverified", result["files"][0]["status"])
        self.assertIn("解析器不可用", result["files"][0]["reason"])
        self.assertNotIn("total_score", result)

    def test_impossible_model_line_reference_is_flagged_without_changing_score(self):
        code = {"file_tree": [{"path": "main.js", "content": "const f = () => 1;\nf();\n"}]}
        facts = analyze_code(code, {})
        result = {"total_score": 100, "dimension_scores": [{"name": "函数", "score": 100, "comment": "main.js 第3行返回结果"}], "issues": [], "report_markdown": "报告"}
        check_citations(result, code, facts)
        self.assertTrue(facts["review_required"])
        self.assertIn("引用位置待复核", result["dimension_scores"][0]["comment"])
        self.assertEqual(100, result["total_score"])
        self.assertIn("共 2 行", result["report_markdown"])

    def test_valid_model_line_reference_is_preserved(self):
        code = {"file_tree": [{"path": "main.py", "content": "def f():\n    return 1\n"}]}
        facts = analyze_code(code, {})
        result = {"total_score": 100, "dimension_scores": [{"name": "函数", "score": 100, "comment": "main.py 第2行返回结果"}], "issues": [], "report_markdown": "报告"}
        check_citations(result, code, facts)
        self.assertFalse(facts["review_required"])
        self.assertEqual([], result["issues"])


class EvidencePipelineTests(unittest.IsolatedAsyncioTestCase):
    async def test_full_ast_evidence_reaches_prompt_and_is_attached_after_model_validation(self):
        request = main.ScoreRequest(code_json={"language": "auto", "file_tree": [{"path": "main.js", "content": "const f = () => 1;"}]}, rubric_json={"dimensions": [{"name": "函数", "max_score": 100}]})
        returned = {"total_score": 93, "dimension_scores": [{"name": "函数", "score": 93, "max_score": 100, "comment": "main.js 第1行定义箭头函数。"}], "issues": [], "file_analysis": [], "report_markdown": "语义评分", "token_usage": 1}
        response = main.httpx.Response(200, request=main.httpx.Request("POST", "http://test/v1/chat/completions"), json={"choices": [{"message": {"content": json.dumps(returned)}}]})
        with patch.object(main, "http_post", new=AsyncMock(return_value=response)) as call:
            result = await main.score_with_workflow(request, "http://test", "", "test", 5)
        prompt = call.call_args.kwargs["json"]["messages"][1]["content"]
        self.assertIn('"node_type": "arrow_function"', prompt)
        self.assertIn("禁止按关键词命中率计分", prompt)
        self.assertEqual(93, result["total_score"])
        self.assertEqual("semantic-v1", result["source_llm_result"]["rule_evidence"]["version"])
        self.assertEqual("verified", result["source_llm_result"]["rule_evidence"]["files"][0]["status"])

    async def test_evidence_endpoint_does_not_call_the_model(self):
        with patch.object(main, "http_post", new=AsyncMock()) as call:
            async with main.httpx.AsyncClient(transport=main.httpx.ASGITransport(app=main.app), base_url="http://test") as client:
                response = await client.post("/code-evidence", json={"code_json": {"file_tree": [{"path": "main.py", "content": "x = 1"}]}, "rubric_json": {}})
        call.assert_not_awaited()
        self.assertEqual(200, response.status_code)
        result = response.json()
        self.assertEqual("verified", result["files"][0]["status"])
