import json
from pathlib import Path
import sys
import unittest
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app.scoring_scope import SCOPE_ID_VERSION, compute_legacy_scope_id, ensure_scope, for_dimensions, scope_ids_compatible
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

    def test_scope_id_v2_matches_java_canonical_sha256_and_supports_legacy_v1(self):
        expected_ids = {
            "pure-java": "37baa651bc5cc5c94b69fc32577a82c127d8146cc0bcd0e0542bc5915a6aabe0",
            "java-with-frontend": "82c014d3c3c4dafad749b096ff8456c2910417568e6e566343e1eabc9c990c6b",
            "third-party-java": "a7be3f51b889729dbafacdcb63805652307f4c78567050f23397211cb1e8e0ab",
            "teacher-starter": "792c93dc3e56b228ee8d8b855731c838c601b5c02df02032587ad4ed73bead02",
            "ast-failure": "0db0b4edd2bdacc67d772f0415bfaa7de4e953feb30c7d1c2708a43fd9d5794f",
            "multi-language": "e8831ad2621fb2eb34cf545ecc2c5680c17d863733bcba05947d3d1d86e3b13f",
            "legacy-ambiguous": "a3c33c5d2edf3c37ac779e289260c1c4e3b988de3651aca04453f34a6466b34d",
            "legacy-requirements": "6da8238bb362778a8cfe4825215d96d012df2932c2e892b219b8ac3b3e4b2c0a",
            "explicit-beats-project": "d70487d8358df31922db03cc46d0ca818331b995b15c4bc9faffcfed265eb9be",
            "dimension-conflict": "54d3fb2c5302b348ad80f29d9e8a2d5d9012255a91c4eb49f8ec8687748c2806",
            "manual-exclusion": "f71561ebd797fe51a145de5ac9d453cf7d28a4df8fd1c4fe8b263a30deda94dd",
            "auto-cpp-headers": "4c4ad982fa624f19bf0980ca6718f24509edfb9aff55bfb01bd92644e095af15",
            "unsupported-dimension-binding": "52f012dc8aacc649b1166f1e0af7d9d084e79c7ad469c6f5d9d89fac3f227730",
        }
        for case in CASES:
            with self.subTest(name=case["name"]):
                code = prepare(case)
                scope = code["scoring_scope"]
                self.assertEqual(SCOPE_ID_VERSION, scope["scope_id_version"])
                self.assertEqual(expected_ids[case["name"]], scope["scope_id"])
                legacy_scope = {k: v for k, v in scope.items() if k != "scope_id_version"}
                legacy_scope["scope_id"] = compute_legacy_scope_id(scope, code["file_tree"])
                self.assertTrue(scope_ids_compatible(legacy_scope, scope, code["file_tree"]))
                self.assertTrue(scope_ids_compatible(scope, legacy_scope, code["file_tree"]))
                self.assertFalse(scope_ids_compatible(scope, {"scope_id": "stale-worker-scope"}, code["file_tree"]))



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
