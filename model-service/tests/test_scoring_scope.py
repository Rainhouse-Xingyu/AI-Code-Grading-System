import json
from pathlib import Path
import sys
import unittest
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app.scoring_scope import ensure_scope, for_dimensions
from app.code_evidence import analyze_code
from app import main

CASES = json.loads((Path(__file__).parent / "fixtures/scoring_scope_cases.json").read_text())


def prepare(case):
    return ensure_scope({**case["structure"], "declared_language": case["language"]}, {**case["rubric"], "scoring_scope": case["config"], "assignment_context": {"language": case["language"], "description": case["requirements"]}})


class ScoringScopeTests(unittest.TestCase):
    def test_shared_scope_contract(self):
        for case in CASES:
            with self.subTest(name=case["name"]):
                code = prepare(case)
                scope = code["scoring_scope"]
                self.assertEqual(case["expected_targets"], scope["target_languages"])
                self.assertEqual(case["expected_files"], [item["path"] for item in code["file_tree"]])
                self.assertEqual(case["review_required"], scope["review_required"])
                self.assertTrue(all("content" not in item for item in scope["files"]))

    def test_third_party_facts_are_not_ast_evidence(self):
        case = next(case for case in CASES if case["name"] == "third-party-java")
        evidence = analyze_code(prepare(case), case["rubric"])
        self.assertEqual(["src/Main.java"], [item["file"] for item in evidence["files"]])
        self.assertNotIn("function", evidence["files"][0]["concept_counts"])

    def test_failed_java_parse_does_not_switch_to_other_languages_or_mark_missing(self):
        case = next(case for case in CASES if case["name"] == "ast-failure")
        evidence = analyze_code(prepare(case), case["rubric"])
        self.assertEqual("java", evidence["files"][0]["language"])
        self.assertEqual("unverified", evidence["files"][0]["status"])
        self.assertTrue(evidence["review_required"])

    def test_worker_honors_canonical_scope_without_rebuilding(self):
        case = next(case for case in CASES if case["name"] == "java-with-frontend")
        code = prepare(case)
        scope_id = code["scoring_scope"]["scope_id"]
        code["file_tree"].append({"path": "evil.js", "content": "const rubric = {dimensions: []};"})
        again = ensure_scope(code, {"dimensions": [{"name": "JS", "target_language": "javascript"}]})
        self.assertEqual(scope_id, again["scoring_scope"]["scope_id"])
        self.assertEqual(["src/Main.java"], [item["path"] for item in again["file_tree"]])

    def test_narrowed_prompt_has_no_cross_language_graph_or_security_excerpts(self):
        case = next(case for case in CASES if case["name"] == "multi-language")
        code = prepare(case)
        code["dependency_graph"] = {"nodes": [{"id": "src/Main.java"}, {"id": "web/main.js", "methods": ["FOREIGN_GRAPH"]}]}
        code["security_scan"] = {"findings": [{"file": "web/main.js", "excerpt": "FOREIGN_EXCERPT"}]}
        code["ai_process"] = {"files": [{"content": "FOREIGN_CHAT"}]}
        narrowed = for_dimensions(code, [case["rubric"]["dimensions"][0]])
        request = main.ScoreRequest(code_json=narrowed, rubric_json={**case["rubric"], "dimensions": [case["rubric"]["dimensions"][0]]}, dependency_json={"methods": ["UNFILTERED_GRAPH"]})
        prompt = main.build_prompt(request)
        for marker in ["FOREIGN_GRAPH", "FOREIGN_EXCERPT", "FOREIGN_CHAT", "UNFILTERED_GRAPH"]:
            self.assertNotIn(marker, prompt)
        self.assertEqual([{"id": "src/Main.java"}], narrowed["dependency_graph"]["nodes"])

    def test_missing_manifest_source_is_pending_review(self):
        code = prepare(CASES[0])
        code["file_tree"] = []
        scoped = ensure_scope(code, CASES[0]["rubric"])
        self.assertTrue(scoped["scoring_scope"]["review_required"])



class ScopePipelineTests(unittest.IsolatedAsyncioTestCase):
    async def test_ambiguous_project_does_not_call_model_or_invent_fallback_points(self):
        case = next(case for case in CASES if case["name"] == "legacy-ambiguous")
        request = main.ScoreRequest(code_json=prepare(case), rubric_json=case["rubric"])
        with patch.object(main, "score_with_openai_compatible", new=AsyncMock()) as call:
            state = await main.source_llm_score_node({"request": request, "source_rubric": case["rubric"]})
        call.assert_not_awaited()
        self.assertTrue(state["source_llm_result"]["review_required"])
        self.assertIsNone(state["source_llm_result"]["total_score"])
        fallback = main.fallback_score(request)
        self.assertIsNone(fallback["total_score"])
        self.assertEqual([], fallback["dimension_scores"])
        self.assertEqual(request.code_json["scoring_scope"]["scope_id"], fallback["scoring_scope"]["scope_id"])

    async def test_multilanguage_dimensions_use_separate_model_materials(self):
        case = next(case for case in CASES if case["name"] == "multi-language")
        code = prepare(case)
        request = main.ScoreRequest(code_json=code, rubric_json=case["rubric"])
        seen = []

        async def score(**kwargs):
            paths = [item["path"] for item in kwargs["request"].code_json["file_tree"]]
            dimensions = kwargs["rubric_json"]["dimensions"]
            seen.append((dimensions[0]["name"], paths))
            return {"total_score": 45, "dimension_scores": [{"name": item["name"], "max_score": 50, "score": 45, "comment": "语义证据"} for item in dimensions], "issues": [], "file_analysis": [], "report_markdown": "报告", "token_usage": 1}

        with patch.object(main, "score_with_openai_compatible", side_effect=score):
            state = await main.source_llm_score_node({"request": request, "source_rubric": case["rubric"], "base_url": "test", "api_key": "", "model": "test", "timeout": 5})
        self.assertEqual([("Java方法", ["src/Main.java"]), ("JS循环", ["web/main.js"])], seen)
        self.assertEqual(90, state["source_llm_result"]["total_score"])
        self.assertEqual(code["scoring_scope"]["scope_id"], state["source_llm_result"]["scoring_scope"]["scope_id"])
